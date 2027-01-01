package lab.watt.hotreload.core.redefine.offset;

import lab.watt.hotreload.core.redefine.safety.ClassStructureDiff;
import lab.watt.hotreload.core.redefine.safety.SafetyCode;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 父类实例字段漂移安全门（WS-D / Phase 2，T303；P3 增强：子孙类多级漂移 + 双 owner 绑定查询）。
 *
 * <p>替换安全门 Phase 1 的 {@code SUPERCLASS_FIELD_DRIFT} 一刀切：当变更类实例字段表变化时，
 * 基于 {@link OffsetBindingIndex}（偏移持有者）与 {@link LayoutPredictor}（布局漂移预测，
 * P3 起覆盖已加载子孙类多级偏移）做精确判决：</p>
 * <ul>
 *   <li>删除字段且偏移持有者绑定其旧偏移 → {@link SafetyCode#DELETED_FIELD_OFFSET_CONFLICT} 拒绝。</li>
 *   <li>新增字段导致已加载子孙偏移漂移：若预测成功且无持有者命中漂移字段 → 允许；
 *       若有命中 → {@link SafetyCode#OFFSET_BINDING_DRIFT} 拒绝。命中查询同时尝试
 *       (变更类, field) 与 (声明类, field)（{@link OffsetBindingIndex#hits(String, String, String)})，
 *       并覆盖已加载子孙类作为 targetOwner 的绑定（继承字段在子孙上解析的场景）。</li>
 *   <li>存在无法预测的类（{@link LayoutPredictor.Prediction#unpredictedClasses()} 非空）：
 *       索引中有相关持有者或严格模式（扫描不完整）→ 保守拒绝；无相关持有者且非严格模式可按设计放行。</li>
 *   <li>预测失败/扫描不完整 → 严格 fail-closed 拒绝（默认）。</li>
 * </ul>
 *
 * <p>仅拦截不会自愈的偏移持有者（VarHandle / Atomic*FieldUpdater / Unsafe.objectFieldOffset）；
 * {@code Field.get/set}、{@code MethodHandle} getter/setter 等 JVM 会自愈的访问器不记入索引，
 * 自然不会命中，不会误杀。</p>
 *
 * <p>本门仅在存在已加载子类时才有意义；无已加载子类时返回 {@link Verdict#applicable() == false}
 * （不适用，放行）。</p>
 */
public final class SuperclassDriftGate {

    private SuperclassDriftGate() {
    }

    /** 判决结果：applicable=false 表示实例字段无变化或无需漂移判定（放行）；否则按 allowed 判定。 */
    public record Verdict(boolean applicable, boolean allowed, SafetyCode code, String reason) {
    }

    /**
     * 对单个变更类做偏移漂移判决。
     *
     * @param className    点分类名
     * @param oldInfo     旧类结构
     * @param newInfo     新类结构
     * @param diff        旧/新差分
     * @param index       偏移绑定索引（可能为 null）
     * @param loadedBytes 全部已加载非 JDK 类旧字节
     * @param loaded      全部已加载类
     */
    public static Verdict decide(String className, ClassStructureDiff.ClassInfo oldInfo,
                                ClassStructureDiff.ClassInfo newInfo, ClassStructureDiff.DiffResult diff,
                                OffsetBindingIndex index, Map<String, byte[]> loadedBytes, Class<?>[] loaded) {
        if (diff == null || (!diff.hasAddedInstanceFields() && !hasRemovedInstanceFields(diff))) {
            return new Verdict(false, true, null, null);
        }
        String internal = className.replace('.', '/');
        // 无已加载子类：布局漂移不影响任何存量实例，直接放行
        if (!hasLoadedSubclass(className, loaded)) {
            return new Verdict(false, true, null, null);
        }
        // 扫描不完整：保守 fail-closed
        if (index == null || !index.isScanComplete()) {
            return new Verdict(true, false, SafetyCode.OFFSET_BINDING_DRIFT,
                    className + ": 偏移持有者扫描不完整，无法证明漂移安全，保守跳过本次重定义");
        }
        // 1) 删除字段：持有者绑定其旧偏移 → 偏移冲突（owner 同时尝试变更类与已加载子孙类）
        for (ClassStructureDiff.FieldInfo field : diff.removedFields()) {
            if (field.isStatic()) {
                continue;
            }
            if (hitAnyOwner(index, internal, field.name(), internal, loaded)) {
                return new Verdict(true, false, SafetyCode.DELETED_FIELD_OFFSET_CONFLICT,
                        className + ": 删除字段 " + field.name() + " 的旧偏移仍被偏移持有者缓存，"
                                + "已加载子类偏移会失效，保守跳过本次重定义，请重启应用");
            }
        }
        // 2) 新增/变化字段：布局漂移预测（含已加载子孙类多级漂移）+ 持有者命中
        byte[] newBytes = newInfo == null ? null : newInfo.bytes();
        LayoutPredictor.Prediction prediction =
                LayoutPredictor.predict(internal, newBytes, loadedBytes, loaded);
        if (!prediction.success()) {
            return new Verdict(true, false, SafetyCode.OFFSET_BINDING_DRIFT,
                    className + ": 布局预测不可用（" + prediction.reason()
                            + "），无法证明偏移漂移安全，保守跳过本次重定义，请重启应用");
        }
        // 2a) 存在无法预测的类：相关持有者或严格模式 → fail-closed；无持有者且非严格 → 按设计放行
        if (!prediction.unpredictedClasses().isEmpty()) {
            if (hasRelatedHolder(index, prediction.unpredictedClasses())) {
                return new Verdict(true, false, SafetyCode.OFFSET_BINDING_DRIFT,
                        className + ": 存在无法预测布局的类 " + prediction.unpredictedClasses()
                                + "，且偏移持有者与其相关，无法证明漂移安全，保守跳过本次重定义，请重启应用");
            }
            // 非严格且无相关持有者：已知漂移字段仍继续检查，未知部分按设计放行
        }
        // 2b) 漂移字段查询：同时尝试 (变更类, field) 与 (声明类, field)，并覆盖子孙类 owner
        for (String driftedField : prediction.driftedFields()) {
            String declaringOwner = prediction.driftedFieldOwners().get(driftedField);
            if (hitAnyOwner(index, internal, driftedField, declaringOwner, loaded)) {
                return new Verdict(true, false, SafetyCode.OFFSET_BINDING_DRIFT,
                        className + ": 字段 " + driftedField + " 偏移漂移且被偏移持有者缓存，"
                                + "已加载子类存量偏移会失效，保守跳过本次重定义，请重启应用");
            }
        }
        return new Verdict(true, true, null, "no offset binding hit on drifted fields, drift allowed");
    }

    /**
     * 字段绑定命中查询（P3 增强）：owner 候选 = 变更类 + 声明类（";" 分隔的遮蔽合并值）
     * + 全部已加载子孙类（继承字段可能在子孙类上以 targetOwner 解析）。
     * Field/MethodHandle 等自愈访问器不入索引，不会命中，不误杀。
     */
    private static boolean hitAnyOwner(OffsetBindingIndex index, String changedInternal,
                                       String fieldName, String declaringOwner, Class<?>[] loaded) {
        if (index == null) {
            return false;
        }
        Set<String> owners = new LinkedHashSet<>();
        owners.add(changedInternal);
        if (declaringOwner != null && !declaringOwner.equals(changedInternal)) {
            for (String part : declaringOwner.split(";")) {
                if (!part.isEmpty()) {
                    owners.add(part);
                }
            }
        }
        owners.addAll(descendantInternalNames(changedInternal, loaded));
        for (String owner : owners) {
            if (index.hits(owner, fieldName)) {
                return true;
            }
        }
        return false;
    }

    /** 索引中是否存在与无法预测的类相关的持有者（持有者自身或其绑定 targetOwner 落在此类集中）。 */
    private static boolean hasRelatedHolder(OffsetBindingIndex index, Set<String> unpredicted) {
        if (index == null || unpredicted == null || unpredicted.isEmpty()) {
            return false;
        }
        for (OffsetBindingIndex.FieldBinding b : index.all()) {
            if (unpredicted.contains(b.holderClass())) {
                return true;
            }
            if (b.targetOwner() != null && unpredicted.contains(b.targetOwner())) {
                return true;
            }
        }
        return false;
    }

    /** 全部已加载子孙类内部名（非 JDK、非数组/基本型、非变更类自身）。 */
    private static Set<String> descendantInternalNames(String changedInternal, Class<?>[] loaded) {
        Set<String> result = new LinkedHashSet<>();
        if (loaded == null) {
            return result;
        }
        Class<?> target = null;
        for (Class<?> cls : loaded) {
            if (cls != null && cls.getName().replace('.', '/').equals(changedInternal)) {
                target = cls;
                break;
            }
        }
        if (target == null) {
            return result;
        }
        for (Class<?> cls : loaded) {
            if (cls == null || cls == target || cls.isPrimitive() || cls.isArray()) {
                continue;
            }
            if (cls.getName().replace('.', '/').equals(changedInternal)) {
                continue;
            }
            try {
                if (target.isAssignableFrom(cls)) {
                    result.add(cls.getName().replace('.', '/'));
                }
            } catch (Throwable ignored) {
                // 忽略个别类反射异常
            }
        }
        return result;
    }

    private static boolean hasRemovedInstanceFields(ClassStructureDiff.DiffResult diff) {
        return diff.removedFields().stream().anyMatch(f -> !f.isStatic());
    }

    private static boolean hasLoadedSubclass(String className, Class<?>[] loaded) {
        return !descendantInternalNames(className.replace('.', '/'), loaded).isEmpty();
    }
}
