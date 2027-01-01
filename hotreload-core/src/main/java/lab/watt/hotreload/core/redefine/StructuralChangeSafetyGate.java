package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;
import lab.watt.hotreload.core.redefine.offset.OffsetBindingIndex;
import lab.watt.hotreload.core.redefine.offset.OffsetGateConfig;
import lab.watt.hotreload.core.redefine.offset.OffsetScanner;
import lab.watt.hotreload.core.redefine.offset.SuperclassDriftGate;
import lab.watt.hotreload.core.redefine.safety.ClassStructureDiff;
import lab.watt.hotreload.core.redefine.safety.LocalClassGuard;
import lab.watt.hotreload.core.redefine.safety.RedefineEntryGate;
import lab.watt.hotreload.core.redefine.safety.RemovedMemberReaders;
import lab.watt.hotreload.core.redefine.safety.SafetyCode;
import lab.watt.hotreload.core.redefine.safety.StructuralChangeDecision;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 危险结构变更安全门 v2（保守 fail-closed，FR-SAFE-01~08）。
 *
 * <p>在把新字节提交给 JVM 之前做精确结构判决：入口字节合法性、枚举常量顺序、Record 组件、
 * 局部类编号漂移、匿名/合成类 schema、字段类型/static 翻转、删除成员的批次外读者分析
 * （{@link RemovedMemberReaders}）、父类实例字段 Phase 1 保守拒绝。逐类给出稳定 code/hint。</p>
 *
 * <p>保持旧构造与 {@link #check(String, List, byte[])} 签名兼容；新增 {@link #analyzeBatch}
 * 批量入口供引擎一次构建 pre/post 世界。</p>
 */
final class StructuralChangeSafetyGate {

    private static final String RESTART_SUFFIX = "，已跳过该类的重定义，请重启应用";

    private final Class<?>[] allLoaded;
    private final Set<String> excludedExact = new HashSet<>();
    private final Set<String> relatedHosts = new HashSet<>();
    private final Map<String, StructuralChangeDecision> stuckCache = new HashMap<>();
    private final Map<String, byte[]> loadedBytes;
    private final ClassDigestRegistry digestRegistry;
    private OffsetBindingIndex offsetIndex;
    /** 本批最终新字节（按类名），供 resource 回退时排除"已是新字节"的假旧字节。 */
    private Map<String, byte[]> newBytesByClass;

    StructuralChangeSafetyGate(Collection<String> batchTargetNames, Class<?>[] allLoaded) {
        this(batchTargetNames, allLoaded, null);
    }

    StructuralChangeSafetyGate(Collection<String> batchTargetNames, Class<?>[] allLoaded,
                              ClassDigestRegistry digestRegistry) {
        this.allLoaded = allLoaded == null ? new Class<?>[0] : allLoaded;
        this.digestRegistry = digestRegistry;
        this.loadedBytes = readAllLoadedBytes(this.allLoaded);
        Set<String> targets = batchTargetNames == null ? Set.of() : new HashSet<>(batchTargetNames);
        excludedExact.addAll(targets);
        for (String target : targets) {
            if (AnonymousClassDriftResolver.isAnonymousLike(target)) {
                String host = AnonymousClassDriftResolver.hostNameOf(target);
                if (host != null) {
                    excludedExact.add(host);
                    relatedHosts.add(host);
                }
            } else {
                relatedHosts.add(target);
            }
        }
    }

    /**
     * 兼容旧 {@code Decision}：包装 {@link StructuralChangeDecision}，暴露 allowed()/hint()，
     * 另提供 code()/readerEvidence()。
     */
    static final class Decision {
        private final StructuralChangeDecision delegate;

        private Decision(StructuralChangeDecision delegate) {
            this.delegate = delegate;
        }

        boolean allowed() {
            return delegate.allowed();
        }

        String hint() {
            return delegate.hint();
        }

        SafetyCode code() {
            return delegate.code();
        }

        List<RemovedMemberReaders.ReaderRef> readerEvidence() {
            return delegate.readerEvidence();
        }
    }

    /**
     * 检查某个待重定义类；返回拒绝时包含带“重启”的可读提示（兼容旧调用路径）。
     */
    Decision check(String className, List<Class<?>> oldClasses, byte[] newBytes) {
        StructuralChangeDecision decision = decideSingle(className, oldClasses, newBytes);
        return new Decision(decision);
    }

    /**
     * 单类判定：构建 pre/post 世界 + 该目标的删除成员读者分析，再走规则流水线。
     */
    private StructuralChangeDecision decideSingle(String className, List<Class<?>> oldClasses, byte[] newBytes) {
        if (className == null || oldClasses == null || oldClasses.isEmpty() || newBytes == null) {
            return StructuralChangeDecision.allow(SafetyCode.ADDED_METHODS_ALLOWED, "no structural change");
        }
        this.newBytesByClass = java.util.Map.of(className, newBytes);
        Map<String, byte[]> loadedBytes = readAllLoadedBytes(allLoaded);
        Map<String, ClassStructureDiff.ClassInfo> preWorld = ClassStructureDiffMap.buildPreWorld(allLoaded, loadedBytes);
        Map<String, ClassStructureDiff.ClassInfo> postWorld = new HashMap<>(preWorld);
        ClassStructureDiff.ClassInfo newInfo = ClassStructureDiff.fromBytes(newBytes);
        if (newInfo == null) {
            return StructuralChangeDecision.reject(SafetyCode.REDEFINE_BYTES_INVALID,
                    className + ": 无法解析新字节码结构，保守跳过本次重定义");
        }
        postWorld.put(className.replace('.', '/'), newInfo);
        ClassStructureDiff.ClassInfo oldInfo = oldClassInfoFor(className, preWorld);
        if (oldInfo == null) {
            oldInfo = ClassStructureDiff.fromClass(oldClasses.get(0));
        }
        if (oldInfo == null) {
            return StructuralChangeDecision.reject(SafetyCode.REDEFINE_BYTES_INVALID,
                    className + ": 无法解析旧类结构，保守跳过本次重定义");
        }
        ClassStructureDiff.DiffResult diff = ClassStructureDiff.diff(oldInfo, newInfo);
        Map<String, ClassStructureDiff.DiffResult> diffs = new HashMap<>();
        diffs.put(className, diff);
        RemovedMemberReaders.Analysis removal = removalAnalysisFor(
                List.of(className), preWorld, postWorld, diffs, loadedBytes);
        return decideTarget(className, newBytes, diff, oldInfo, removal, allLoaded, preWorld);
    }

    /**
     * 批量分析：一次构建 pre/post 世界，逐类输出 {@link StructuralChangeDecision}。
     *
     * @param targets          待重定义目标类名（点分）
     * @param finalBytes       目标类名 → 最终提交字节
     * @param allLoaded        全部已加载类
     */
    Map<String, StructuralChangeDecision> analyzeBatch(Collection<String> targets,
                                                         Map<String, byte[]> finalBytes,
                                                         Class<?>[] allLoaded) {
        Map<String, StructuralChangeDecision> results = new LinkedHashMap<>();
        if (targets == null || targets.isEmpty() || finalBytes == null) {
            return results;
        }
        this.newBytesByClass = new HashMap<>(finalBytes);
        // 1) 构建 pre 世界（读已加载类旧字节）
        Map<String, byte[]> loadedBytes = readAllLoadedBytes(allLoaded == null ? this.allLoaded : allLoaded);
        Map<String, ClassStructureDiff.ClassInfo> preWorld = ClassStructureDiffMap.buildPreWorld(
                allLoaded == null ? this.allLoaded : allLoaded, loadedBytes);
        // 2) 构建 post 世界（叠加本批新字节）
        Map<String, ClassStructureDiff.ClassInfo> postWorld = new HashMap<>(preWorld);
        for (Map.Entry<String, byte[]> entry : finalBytes.entrySet()) {
            ClassStructureDiff.ClassInfo info = ClassStructureDiff.fromBytes(entry.getValue());
            if (info != null) {
                postWorld.put(entry.getKey().replace('.', '/'), info);
            }
        }

        // 3) 计算每个目标的 diff
        Map<String, ClassStructureDiff.DiffResult> diffs = new LinkedHashMap<>();
        Map<String, ClassStructureDiff.ClassInfo> oldInfos = new HashMap<>();
        for (String target : targets) {
            byte[] newBytes = finalBytes.get(target);
            ClassStructureDiff.ClassInfo oldInfo = oldInfos.computeIfAbsent(target,
                    k -> oldClassInfoFor(k, preWorld));
            ClassStructureDiff.ClassInfo newInfo = ClassStructureDiff.fromBytes(newBytes);
            oldInfos.put(target, oldInfo);
            if (oldInfo == null || newInfo == null) {
                results.put(target, StructuralChangeDecision.reject(
                        SafetyCode.REDEFINE_BYTES_INVALID,
                        target + ": 无法解析旧/新类结构，保守跳过本次重定义"));
                continue;
            }
            diffs.put(target, ClassStructureDiff.diff(oldInfo, newInfo));
        }

        // 4) 删除成员读者分析（一次扫描，覆盖全部目标）
        RemovedMemberReaders.Analysis removal = removalAnalysisFor(targets, preWorld, postWorld, diffs, loadedBytes);

        // 5) 逐类规则判定
        for (String target : targets) {
            results.put(target, decideTarget(target, finalBytes.get(target), diffs.get(target),
                    oldInfos.get(target), removal, allLoaded == null ? this.allLoaded : allLoaded, preWorld));
        }
        return results;
    }

    /**
     * 对给定目标集合做一次删除成员读者分析（pre/post 世界共享）。
     */
    private RemovedMemberReaders.Analysis removalAnalysisFor(Collection<String> targetNames,
                                                            Map<String, ClassStructureDiff.ClassInfo> preWorld,
                                                            Map<String, ClassStructureDiff.ClassInfo> postWorld,
                                                            Map<String, ClassStructureDiff.DiffResult> diffs,
                                                            Map<String, byte[]> loadedBytes) {
        Map<String, Set<ClassStructureDiff.MemberRef>> changedMembersByTarget = new HashMap<>();
        Set<String> batchRelated = new HashSet<>(excludedExact);
        for (String target : targetNames) {
            ClassStructureDiff.DiffResult diff = diffs.get(target);
            if (diff == null) {
                continue;
            }
            Set<ClassStructureDiff.MemberRef> members = new LinkedHashSet<>(diff.removedOrChangedMembers());
            if (!members.isEmpty()) {
                changedMembersByTarget.put(target.replace('.', '/'), members);
            }
        }
        if (changedMembersByTarget.isEmpty()) {
            return new RemovedMemberReaders.Analysis(false, Set.of());
        }
        return RemovedMemberReaders.analyze(preWorld, postWorld,
                targetNames.stream().map(t -> t.replace('.', '/')).toList(),
                changedMembersByTarget, batchRelated, internal -> loadedBytes.get(internal));
    }

    private StructuralChangeDecision decideTarget(String className, byte[] newBytes,
                                                  ClassStructureDiff.DiffResult diff,
                                                  ClassStructureDiff.ClassInfo oldInfo,
                                                  RemovedMemberReaders.Analysis removal,
                                                  Class<?>[] loaded,
                                                  Map<String, ClassStructureDiff.ClassInfo> preWorld) {
        String internal = className.replace('.', '/');
        ClassStructureDiff.ClassInfo newInfo = ClassStructureDiff.fromBytes(newBytes);

        // 1) 入口字节合法性
        if (!RedefineEntryGate.isValid(newBytes)) {
            return rejectWithStuck(className, SafetyCode.REDEFINE_BYTES_INVALID,
                    className + ": 入口字节非法（magic/版本/常量池），保守跳过本次重定义");
        }

        // 2) 枚举常量顺序/删除
        if (oldInfo.isEnum() && (diff.enumConstantsRemoved() || diff.enumConstantsReordered())) {
            return rejectWithStuck(className, SafetyCode.ENUM_ORDER_CHANGED,
                    className + ": 枚举常量发生重排/前插/删除已有常量，ordinal 会错位，保守跳过本次重定义");
        }

        // 3) Record 组件变化
        if (isRecord(newInfo) && diff.recordComponentsChanged()) {
            return rejectWithStuck(className, SafetyCode.RECORD_COMPONENT_CHANGED,
                    className + ": Record 组件发生变化，无法安全热替换，保守跳过本次重定义");
        }

        // 4) 局部类漂移（传入非空 preWorld 以收集同名兄弟局部类）
        if (LocalClassGuard.hasDrift(internal, oldInfo, newInfo, preWorld)) {
            return rejectWithStuck(className, SafetyCode.LOCAL_CLASS_DRIFT,
                    className + ": 局部类编号漂移，无法一一对应，整宿主族跳过本次重定义，请重启应用");
        }

        // 5) 匿名/合成类 schema 变化
        if ((newInfo.isAnonymousLike() || newInfo.isSynthetic() || oldInfo.isAnonymousLike() || oldInfo.isSynthetic())
                && schemaChanged(diff)) {
            return rejectWithStuck(className, SafetyCode.ANONYMOUS_SYNTHETIC_SCHEMA_CHANGED,
                    className + ": 匿名/合成类成员 schema 发生变化，保守跳过本次重定义，请重启应用");
        }

        // 6) 字段类型变化 / static 翻转
        for (ClassStructureDiff.FieldInfo field : diff.changedFields()) {
            ClassStructureDiff.FieldInfo oldField = findField(oldInfo, field.name());
            if (oldField != null && !oldField.descriptor().equals(field.descriptor())) {
                return rejectWithStuck(className, SafetyCode.FIELD_TYPE_CHANGED,
                        className + ": 字段 " + field.name() + " 类型由 " + oldField.descriptor()
                                + " 变为 " + field.descriptor() + "，保守跳过本次重定义");
            }
            if (oldField != null && oldField.isStatic() != field.isStatic()) {
                return rejectWithStuck(className, SafetyCode.FIELD_STATIC_FLIP,
                        className + ": 字段 " + field.name() + " static/instance 翻转，保守跳过本次重定义");
            }
        }

        // 7) 父类实例字段变化 → 偏移/布局安全门（Phase 2），未启用或不可用回退 Phase 1 保守拒绝
        if (diff.hasAddedInstanceFields() || hasRemovedInstanceFields(diff)) {
            if (OffsetGateConfig.isEnabled()) {
                OffsetBindingIndex index = offsetIndex(loaded);
                SuperclassDriftGate.Verdict verdict = SuperclassDriftGate.decide(
                        className, oldInfo, newInfo, diff, index, loadedBytes, loaded);
                if (verdict.applicable()) {
                    if (!verdict.allowed()) {
                        return rejectWithStuck(className, verdict.code(), verdict.reason());
                    }
                    // 允许：继续后续删除成员分析（step 8）
                }
                // 不适用（无已加载子类/无实例字段变化）：继续
            } else if (hasLoadedSubclass(className, oldInfo, loaded)) {
                return rejectWithStuck(className, SafetyCode.SUPERCLASS_FIELD_DRIFT,
                        className + ": 父类实例字段变化但堆上仍存在已加载子类，布局变更无法安全热替换，请重启应用");
            }
        }

        // 8) 删除/签名变化成员 → 删除成员读者分析
        if (diff.hasDeletedOrChangedMembers()) {
            if (removal != null && removal.dangerous(internal)) {
                SafetyCode code = pickDeletionCode(removal, internal);
                String reason = className + ": 删除/签名变化成员仍被批次外读者引用（"
                        + describeEvidence(removal.evidence(internal)) + "），保守跳过本次重定义";
                List<RemovedMemberReaders.ReaderRef> evidence = removal.evidence(internal);
                logSkipped(className, code, reason);
                return StructuralChangeDecision.reject(code, reason, evidence);
            }
            if (removal != null && removal.globalInconclusive() && removal.analyzedTargets().contains(internal)) {
                String reason = className + ": 删除成员分析存在无法判定的读者（字节缺失/解析失败），fail-closed 跳过本次重定义";
                logSkipped(className, SafetyCode.DELETED_MEMBER_INCONCLUSIVE, reason);
                return StructuralChangeDecision.reject(SafetyCode.DELETED_MEMBER_INCONCLUSIVE, reason,
                        removal.inconclusive().getOrDefault(internal, List.of()));
            }
        }

        // 放行：记录新增字段/方法（供日志/InitFix 参考）
        SafetyCode allowCode;
        if (oldInfo.isEnum() && isTailAppendEnum(oldInfo, newInfo)) {
            allowCode = SafetyCode.ENUM_TAIL_APPEND_ALLOWED;
        } else if (diff.hasAddedInstanceFields()) {
            allowCode = SafetyCode.ADDED_INSTANCE_FIELDS_ALLOWED;
        } else if (diff.hasAddedStaticFields()) {
            allowCode = SafetyCode.ADDED_STATIC_FIELDS_ALLOWED;
        } else {
            allowCode = SafetyCode.ADDED_METHODS_ALLOWED;
        }
        return StructuralChangeDecision.allow(allowCode, "structural change allowed");
    }

    private static boolean isTailAppendEnum(ClassStructureDiff.ClassInfo oldInfo, ClassStructureDiff.ClassInfo newInfo) {
        List<String> oldConstants = oldInfo.enumConstants();
        List<String> newConstants = newInfo.enumConstants();
        if (newConstants.size() <= oldConstants.size()) {
            return false;
        }
        for (int i = 0; i < oldConstants.size(); i++) {
            if (!oldConstants.get(i).equals(newConstants.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isRecord(ClassStructureDiff.ClassInfo info) {
        return info != null && "java/lang/Record".equals(info.superName());
    }

    private static boolean schemaChanged(ClassStructureDiff.DiffResult diff) {
        return !diff.addedFields().isEmpty() || !diff.removedFields().isEmpty() || !diff.changedFields().isEmpty()
                || !diff.addedMethods().isEmpty() || !diff.removedMethods().isEmpty() || !diff.changedMethods().isEmpty();
    }

    private static boolean hasRemovedInstanceFields(ClassStructureDiff.DiffResult diff) {
        return diff.removedFields().stream().anyMatch(f -> !f.isStatic());
    }

    private static ClassStructureDiff.FieldInfo findField(ClassStructureDiff.ClassInfo info, String name) {
        if (info == null) {
            return null;
        }
        for (ClassStructureDiff.FieldInfo field : info.fields()) {
            if (field.name().equals(name)) {
                return field;
            }
        }
        return null;
    }

    private boolean hasLoadedSubclass(String className, ClassStructureDiff.ClassInfo oldInfo, Class<?>[] loaded) {
        Class<?> oldClass = findLoadedClass(className);
        if (oldClass == null) {
            return false;
        }
        for (Class<?> cls : loaded) {
            if (cls == null || cls == oldClass) {
                continue;
            }
            try {
                if (cls.isPrimitive() || cls.isArray() || cls.getName().equals(className)) {
                    continue;
                }
                if (oldClass.isAssignableFrom(cls)) {
                    return true;
                }
            } catch (Throwable ignored) {
                // 忽略个别类反射异常
            }
        }
        return false;
    }

    private Class<?> findLoadedClass(String className) {
        for (Class<?> cls : allLoaded) {
            if (cls != null && cls.getName().equals(className)) {
                return cls;
            }
        }
        return null;
    }

    /** 懒加载偏移绑定索引（仅当偏移安全门启用且首次需要时扫描一次）。 */
    private OffsetBindingIndex offsetIndex(Class<?>[] loaded) {
        if (offsetIndex == null) {
            offsetIndex = OffsetScanner.scan(loaded == null ? allLoaded : loaded, loadedBytes);
        }
        return offsetIndex;
    }

    private SafetyCode pickDeletionCode(RemovedMemberReaders.Analysis removal, String internal) {
        if (!removal.abstractMissing().getOrDefault(internal, List.of()).isEmpty()) {
            return SafetyCode.DELETED_MEMBER_ABSTRACT_MISSING;
        }
        if (!removal.dispatchShifted().getOrDefault(internal, List.of()).isEmpty()) {
            return SafetyCode.DELETED_MEMBER_DISPATCH_SHIFTED;
        }
        if (!removal.incompatibleAccess().getOrDefault(internal, List.of()).isEmpty()) {
            return SafetyCode.DELETED_MEMBER_INCOMPATIBLE_ACCESS;
        }
        return SafetyCode.DELETED_MEMBER_READERS;
    }

    private static String describeEvidence(List<RemovedMemberReaders.ReaderRef> evidence) {
        if (evidence == null || evidence.isEmpty()) {
            return "unknown";
        }
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < Math.min(3, evidence.size()); i++) {
            parts.add(evidence.get(i).toString());
        }
        if (evidence.size() > 3) {
            parts.add("等 " + evidence.size() + " 个");
        }
        return String.join("; ", parts);
    }

    private void logSkipped(String className, SafetyCode code, String reason) {
        String line = "[HOTRELOAD-SKIPPED] " + className + ": " + code + ": " + reason;
        boolean stuck = stuckCache.containsKey(className + ":" + code);
        if (stuck) {
            HotReloadLog.warn(line + " [LAYOUT-STUCK]");
        } else {
            stuckCache.put(className + ":" + code, StructuralChangeDecision.allow(code, reason));
            HotReloadLog.warn(line);
        }
    }

    private StructuralChangeDecision rejectWithStuck(String className, SafetyCode code, String reason) {
        logSkipped(className, code, reason);
        return StructuralChangeDecision.reject(code, reason);
    }

    // ------------------------------------------------------------------
    // 旧类 ClassInfo 构建（优先读旧字节，退化为反射）
    // ------------------------------------------------------------------

    private ClassStructureDiff.ClassInfo oldClassInfoFor(String className, Map<String, ClassStructureDiff.ClassInfo> preWorld) {
        if (preWorld != null) {
            ClassStructureDiff.ClassInfo info = preWorld.get(className.replace('.', '/'));
            if (info != null) {
                return info;
            }
        }
        Class<?> cls = findLoadedClass(className);
        if (cls != null) {
            // 优先从缓存读取真实旧字节（类加载时记录的原始字节）；watch 根类走 oldBytes，
            // 生成类走全量 loadedBytesCache（见 ClassDigestRegistry.loadedBytesOf）
            byte[] bytes = loadedBytesOf(cls);
            if (bytes != null) {
                return ClassStructureDiff.fromBytes(bytes);
            }
            // 缓存未命中：回退读 resource，但校验 resource 字节不是新字节（重编译后 resource 是新字节）
            byte[] resourceBytes = readLoadedClassBytesStatic(cls);
            if (resourceBytes != null && !isSameAsNewBytes(className, resourceBytes)) {
                return ClassStructureDiff.fromBytes(resourceBytes);
            }
            // resource 字节与新字节相同（重编译已覆盖）或读不到：旧结构走反射快照兜底，
            // 指令级读者扫描因无可靠旧字节会 fail-closed
            return ClassStructureDiff.fromClass(cls);
        }
        return null;
    }

    private Map<String, byte[]> readAllLoadedBytes(Class<?>[] loaded) {
        Map<String, byte[]> bytesByName = new HashMap<>();
        if (loaded == null) {
            return bytesByName;
        }
        for (Class<?> cls : loaded) {
            if (isIgnoredFromAppWorld(cls)) {
                continue;
            }
            String internalName = cls.getName().replace('.', '/');
            // 优先从缓存读取真实旧字节；缓存未命中回退 resource，但排除与新字节相同的（重编译后新字节）
            byte[] bytes = loadedBytesOf(cls);
            if (bytes == null) {
                bytes = readLoadedClassBytesStatic(cls);
                if (bytes != null && isSameAsNewBytes(cls.getName(), bytes)) {
                    bytes = null; // resource 是新字节，不能当旧字节
                }
            }
            if (bytes != null) {
                bytesByName.put(internalName, bytes);
            }
        }
        return bytesByName;
    }

    private byte[] readLoadedClassBytes(Class<?> cls) {
        // 优先从缓存读取真实旧字节；缓存未命中回退 resource（排除新字节）
        byte[] bytes = loadedBytesOf(cls);
        if (bytes != null) {
            return bytes;
        }
        byte[] resource = readLoadedClassBytesStatic(cls);
        return (resource != null && !isSameAsNewBytes(cls.getName(), resource)) ? resource : null;
    }

    /**
     * 判断 resource 字节是否与新字节相同（重编译后 resource 是新字节，不能当旧字节）。
     * 比对 SHA-256 摘要：新字节由引擎传入 finalBytes，这里按类名查 finalBytes 摘要。
     */
    private boolean isSameAsNewBytes(String className, byte[] resourceBytes) {
        if (newBytesByClass == null) {
            return false; // 尚未设置新字节（如构造期扫描），不排除
        }
        byte[] newBytes = newBytesByClass.get(className);
        if (newBytes == null || newBytes.length != resourceBytes.length) {
            return false;
        }
        // 快速长度+逐字节比对（避免引入摘要依赖）
        for (int i = 0; i < resourceBytes.length; i++) {
            if (resourceBytes[i] != newBytes[i]) {
                return false;
            }
        }
        return true;
    }

    /** 从缓存读取类加载时的原始字节（真实旧字节）；优先 oldBytes（重定义后语义正确），回退全量非 JDK 缓存。 */
    private byte[] loadedBytesOf(Class<?> cls) {
        return digestRegistry == null ? null : digestRegistry.loadedBytesOf(cls);
    }

    private static byte[] readLoadedClassBytesStatic(Class<?> cls) {
        ClassLoader loader = cls.getClassLoader();
        if (loader == null) {
            return null;
        }
        String name = cls.getName();
        if (isStandardLibraryClass(name)) {
            return null;
        }
        try (InputStream in = loader.getResourceAsStream(name.replace('.', '/') + ".class")) {
            if (in == null) {
                return null;
            }
            return in.readAllBytes();
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isStandardLibraryClass(String name) {
        return name.startsWith("java.") || name.startsWith("javax.")
                || name.startsWith("jdk.") || name.startsWith("sun.")
                || name.startsWith("com.sun.");
    }

    /**
     * 不进入应用类型世界（preWorld / 加载字节缓存）的类：基本类型/数组、JDK 平台类、
     * bootstrap 加载的类，以及 HotReload agent 自身与被 shade 的依赖（ASM / ByteBuddy）。
     * 这些类没有应用类文件资源可读，混入读者扫描会因 UNREADABLE_BYTES 触发全局 fail-closed，
     * 导致任何删除成员都被误拒。
     */
    private static boolean isIgnoredFromAppWorld(Class<?> cls) {
        if (cls == null || cls.isPrimitive() || cls.isArray() || cls.getClassLoader() == null) {
            return true;
        }
        String name = cls.getName();
        if (isStandardLibraryClass(name)) {
            return true;
        }
        return name.startsWith("lab.watt.hotreload.core.")
                || name.startsWith("lab.watt.hotreload.agent.")
                || name.startsWith("lab.watt.hotreload.api.")
                || name.startsWith("lab.watt.hotreload.plugin.")
                || name.startsWith("lab.watt.hotreload.dev.")
                || name.startsWith("net.bytebuddy.")
                || name.startsWith("org.objectweb.asm.");
    }

    private static final class ClassStructureDiffMap {
        private ClassStructureDiffMap() {
        }

        static Map<String, ClassStructureDiff.ClassInfo> buildPreWorld(Class<?>[] allLoaded,
                                                                       Map<String, byte[]> loadedBytes) {
            Map<String, ClassStructureDiff.ClassInfo> world = new HashMap<>();
            if (allLoaded == null) {
                return world;
            }
            for (Class<?> cls : allLoaded) {
                if (isIgnoredFromAppWorld(cls)) {
                    continue;
                }
                String internal = cls.getName().replace('.', '/');
                if (world.containsKey(internal)) {
                    continue;
                }
                byte[] bytes = loadedBytes.get(internal);
                ClassStructureDiff.ClassInfo info = bytes == null
                        ? ClassStructureDiff.fromClass(cls)
                        : ClassStructureDiff.fromBytes(bytes);
                if (info == null) {
                    info = ClassStructureDiff.fromClass(cls);
                }
                if (info != null) {
                    world.put(internal, info);
                }
            }
            return world;
        }
    }
}
