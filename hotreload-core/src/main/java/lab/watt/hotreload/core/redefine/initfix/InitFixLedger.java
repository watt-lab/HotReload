package lab.watt.hotreload.core.redefine.initfix;

import lab.watt.hotreload.core.HotReloadLog;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 失败台账（FR-INIT-10）：弱引用 Class 键 + 引用队列清理，六类失败码，
 * 成功/字段消失/零值等价出账；待补补丁 TTL 清理并记账。不得强引用 Class。
 */
public class InitFixLedger {

    /** 六类失败码。 */
    public enum ReasonCode {
        ANALYSIS_REJECTED,
        RUNTIME_EXCEPTION,
        DEPENDENCY_SKIPPED,
        REDEFINE_FAILED,
        PLAN_EXCEPTION,
        TTL_EXPIRED
    }

    /** 台账条目（最小字段集）。 */
    record Entry(ReasonCode reasonCode, String detail, int attempts, long firstAt,
                 long lastAttempt, long ttlMs) {
    }

    /** 台账快照条目（供 /diagnose、/inspect 暴露，含归属类名）。 */
    public record LedgerEntry(String owner, String field, ReasonCode reasonCode,
                              String detail, int attempts, long lastAttempt) {
    }

    private static final long DEFAULT_TTL_MS = 5 * 60 * 1000L;

    private final long ttlMs;
    private final ConcurrentHashMap<WeakClassKey, ConcurrentHashMap<String, Entry>> store =
            new ConcurrentHashMap<>();
    private final ReferenceQueue<Class<?>> queue = new ReferenceQueue<>();

    InitFixLedger() {
        this(DEFAULT_TTL_MS);
    }

    InitFixLedger(long ttlMs) {
        this.ttlMs = ttlMs > 0 ? ttlMs : DEFAULT_TTL_MS;
    }

    /** 记录一次失败（attempts 递增；首次记录时间保留）。 */
    public void recordFailure(Class<?> owner, String field, ReasonCode reasonCode, String detail) {
        if (owner == null || field == null || reasonCode == null) {
            return;
        }
        store.computeIfAbsent(new WeakClassKey(owner, queue), key -> new ConcurrentHashMap<>())
                .compute(field, (name, existing) -> {
                    long now = System.currentTimeMillis();
                    if (existing == null) {
                        return new Entry(reasonCode, detail, 1, now, now, ttlMs);
                    }
                    return new Entry(existing.reasonCode(), existing.detail(),
                            existing.attempts() + 1, existing.firstAt(), now, existing.ttlMs());
                });
    }

    /** 成功/字段消失时出账。 */
    void clear(Class<?> owner, String field) {
        if (owner == null || field == null) {
            return;
        }
        prune();
        WeakClassKey key = findKey(owner);
        if (key != null) {
            ConcurrentHashMap<String, Entry> byClass = store.get(key);
            if (byClass != null) {
                byClass.remove(field);
            }
        }
    }

    /** 出整类台账（类卸载/全清）。 */
    void clearClass(Class<?> owner) {
        if (owner == null) {
            return;
        }
        prune();
        WeakClassKey key = findKey(owner);
        if (key != null) {
            store.remove(key);
        }
    }

    /**
     * 台账中仍待补的字段名（字段仍存在于当前类时重新进入分析）。
     *
     * @param owner           目标类
     * @param currentFieldNames 当前类全部实例字段名（含旧字段），返回其中台账 pending 的字段
     */
    Set<String> pendingFor(Class<?> owner, Set<String> currentFieldNames) {
        prune();
        if (owner == null) {
            return Set.of();
        }
        WeakClassKey key = findKey(owner);
        if (key == null) {
            return Set.of();
        }
        ConcurrentHashMap<String, Entry> byClass = store.get(key);
        if (byClass == null || byClass.isEmpty()) {
            return Set.of();
        }
        Set<String> pending = new LinkedHashSet<>();
        for (String field : byClass.keySet()) {
            if (currentFieldNames == null || currentFieldNames.contains(field)) {
                pending.add(field);
            }
        }
        return pending;
    }

    /** TTL 清理：过期条目记 TTL_EXPIRED 出账一次（不无限重试）。 */
    int pruneExpired() {
        prune();
        int[] expired = new int[1];
        for (Map.Entry<WeakClassKey, ConcurrentHashMap<String, Entry>> classEntry : store.entrySet()) {
            classEntry.getValue().entrySet().removeIf(entry -> {
                Entry e = entry.getValue();
                if (System.currentTimeMillis() - e.lastAttempt() > e.ttlMs()) {
                    expired[0]++;
                    return true;
                }
                return false;
            });
        }
        return expired[0];
    }

    /** 队列清理 + 移除已回收类的空桶（懒执行）。 */
    private void prune() {
        WeakClassKey removed;
        while ((removed = (WeakClassKey) queue.poll()) != null) {
            store.remove(removed);
        }
    }

    private WeakClassKey findKey(Class<?> owner) {
        for (WeakClassKey key : store.keySet()) {
            if (key.get() == owner) {
                return key;
            }
        }
        return null;
    }

    /** 台账快照（测试/观测用）。 */
    List<String> snapshot(Class<?> owner) {
        prune();
        List<String> entries = new ArrayList<>();
        WeakClassKey key = findKey(owner);
        if (key != null) {
            ConcurrentHashMap<String, Entry> byClass = store.get(key);
            if (byClass != null) {
                for (Map.Entry<String, Entry> entry : byClass.entrySet()) {
                    entries.add(entry.getKey() + "=" + entry.getValue().reasonCode());
                }
            }
        }
        return entries;
    }

    /**
     * 全量台账快照（供 /diagnose、/inspect 暴露）：遍历所有仍存活的弱引用类桶，
     * 输出含归属类名、字段、失败码、明细、尝试次数与最近尝试时间的结构化条目。
     */
    public List<LedgerEntry> allEntries() {
        prune();
        List<LedgerEntry> all = new ArrayList<>();
        for (Map.Entry<WeakClassKey, ConcurrentHashMap<String, Entry>> classEntry : store.entrySet()) {
            Class<?> owner = classEntry.getKey().get();
            String ownerName = owner != null ? owner.getName() : "<unknown>";
            for (Map.Entry<String, Entry> entry : classEntry.getValue().entrySet()) {
                Entry e = entry.getValue();
                all.add(new LedgerEntry(ownerName, entry.getKey(), e.reasonCode(),
                        e.detail(), e.attempts(), e.lastAttempt()));
            }
        }
        return all;
    }

    /** 弱引用 Class 键：按引用对象身份比较，引用清理后可从 map 移除。 */
    private static final class WeakClassKey extends WeakReference<Class<?>> {
        private final int identityHash;

        WeakClassKey(Class<?> referent, ReferenceQueue<Class<?>> queue) {
            super(referent, queue);
            this.identityHash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return identityHash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof WeakClassKey that)) {
                return false;
            }
            Class<?> mine = get();
            return mine != null && mine == that.get();
        }
    }

    /** 测试辅助：注入异常钩子记录日志（避免日志在测试中刷屏的默认实现）。 */
    static void debug(String message) {
        HotReloadLog.debug(message);
    }
}
