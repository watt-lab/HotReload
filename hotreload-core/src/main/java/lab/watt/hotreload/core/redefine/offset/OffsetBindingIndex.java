package lab.watt.hotreload.core.redefine.offset;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 偏移绑定索引（WS-D / Phase 2）。
 *
 * <p>记录“哪些已加载类缓存了哪些字段的字段偏移”（三类持有者：VarHandle / Atomic*FieldUpdater /
 * Unsafe.objectFieldOffset）。索引键为持有者类（内部名），值为该持有者缓存的所有字段绑定集合。</p>
 *
 * <p>绑定中 {@code targetOwner} 或 {@code fieldName} 为 {@code null} 表示该维度的字段未知
 * （wildcard），匹配时按“任意字段变化”命中（保守命中）。</p>
 */
public final class OffsetBindingIndex {

    /** 偏移持有者类型。 */
    public enum Kind {
        /** VarHandle（findVarHandle / unreflectVarHandle / ConstantBootstraps.fieldVarHandle）。 */
        VAR_HANDLE,
        /** AtomicIntegerFieldUpdater / AtomicLongFieldUpdater / AtomicReferenceFieldUpdater。 */
        ATOMIC_FIELD_UPDATER,
        /** sun.misc.Unsafe.objectFieldOffset。 */
        UNSAFE_OFFSET
    }

    /** 单条偏移绑定。 */
    public record FieldBinding(String holderClass, String targetOwner, String fieldName, Kind kind,
                               String method, boolean wildcard) {
        public FieldBinding {
            if (holderClass == null) {
                holderClass = "";
            }
            if (kind == null) {
                kind = Kind.UNSAFE_OFFSET;
            }
        }
    }

    private final Map<String, Set<FieldBinding>> byHolder = new ConcurrentHashMap<>();
    private volatile boolean scanComplete = true;

    /** 记录一条具体绑定（targetOwner/fieldName 可为 null，表示该维度 wildcard）。 */
    public void add(String holderClass, String targetOwner, String fieldName, Kind kind, String method) {
        boolean wildcard = targetOwner == null && fieldName == null;
        byHolder.computeIfAbsent(holderClass == null ? "" : holderClass, k -> new LinkedHashSet<>())
                .add(new FieldBinding(holderClass, targetOwner, fieldName, kind, method, wildcard));
    }

    /** 记录一条完全 wildcard 绑定（持有者缓存了 owner 与字段名均未知的字段偏移）。 */
    public void addWildcard(String holderClass, Kind kind, String method) {
        add(holderClass, null, null, kind, method);
    }

    /**
     * 判断给定 targetOwner.fieldName 是否命中任一绑定（含 wildcard 命中）。
     *
     * @param targetOwner 被变更类内部名
     * @param fieldName   字段名
     */
    public boolean hits(String targetOwner, String fieldName) {
        if (targetOwner == null && fieldName == null) {
            return hasBindings();
        }
        for (Set<FieldBinding> set : byHolder.values()) {
            for (FieldBinding b : set) {
                if (b.targetOwner() != null && !b.targetOwner().equals(targetOwner)) {
                    continue;
                }
                if (b.fieldName() != null && !b.fieldName().equals(fieldName)) {
                    continue;
                }
                // 命中：wildcard（两者皆 null）或具体匹配
                return true;
            }
        }
        return false;
    }

    /**
     * 双 owner 命中查询（P3 增强）：同时尝试 {@code (targetOwner, fieldName)} 与
     * {@code (declaringOwner, fieldName)}。
     *
     * <p>用于继承字段漂移场景：字段实际声明于父类（declaringOwner，通常即变更类），
     * 但持有者可能以子孙类为 targetOwner 解析该字段（如 {@code findVarHandle(Mid.class, "base")}
     * 中 base 声明于 Root）。只查单一 owner 会漏掉子孙视角的绑定，导致误放行。</p>
     *
     * @param targetOwner   变更类内部名
     * @param fieldName     字段名
     * @param declaringOwner 字段实际声明类内部名（可与 targetOwner 相同）
     */
    public boolean hits(String targetOwner, String fieldName, String declaringOwner) {
        if (hits(targetOwner, fieldName)) {
            return true;
        }
        if (declaringOwner != null && !declaringOwner.equals(targetOwner)) {
            return hits(declaringOwner, fieldName);
        }
        return false;
    }

    /** 是否存在任何绑定。 */
    public boolean hasBindings() {
        return !byHolder.isEmpty();
    }

    /** 全部绑定（按 holder 分组）。 */
    public Map<String, Set<FieldBinding>> byHolder() {
        return byHolder;
    }

    /** 所有绑定（扁平集合，便于测试断言）。 */
    public List<FieldBinding> all() {
        List<FieldBinding> result = new ArrayList<>();
        for (Set<FieldBinding> set : byHolder.values()) {
            result.addAll(set);
        }
        return result;
    }

    /** 扫描是否完整（所有已加载非 JDK 类字节均可读且可解析）。 */
    public boolean isScanComplete() {
        return scanComplete;
    }

    /** 标记扫描完整性；不完整时严格模式 fail-closed。 */
    public void markScanComplete(boolean complete) {
        this.scanComplete = complete;
    }

    @Override
    public String toString() {
        return "OffsetBindingIndex{holders=" + byHolder.size() + ", scanComplete=" + scanComplete + "}";
    }
}
