package lab.watt.hotreload.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单次重载的耗时采集器：在 dispatcher 线程上顺序记录各阶段耗时（纳秒精度，对外毫秒）。
 *
 * <p>非线程安全，仅由 {@link ReloadCoordinator#flush()} 所在线程使用；
 * 引擎内部（安全门分析、Phase A/B/C）通过参数传入本采集器记录细分耗时。</p>
 */
public final class ReloadTimingTracker {

    private final long slowPluginThresholdMs;

    private long debounceMs;
    private long flushStartNanos = -1L;
    private long collectEndNanos = -1L;
    private long engineStartNanos = -1L;
    private long engineEndNanos = -1L;
    private long pluginSegmentStartNanos = -1L;
    private long pluginRefreshNanos;
    private long totalEndNanos = -1L;
    private long safetyGateNanos;
    private long phaseANanos;
    private long phaseBNanos;
    private long phaseCNanos;
    private final Map<String, Long> pluginTimingsMs = new LinkedHashMap<>();

    public ReloadTimingTracker(long slowPluginThresholdMs) {
        this.slowPluginThresholdMs = slowPluginThresholdMs;
    }

    /** 慢插件阈值（毫秒），0 表示不判定慢插件。 */
    long slowPluginThresholdMs() {
        return slowPluginThresholdMs;
    }

    /** 防抖等待时长（首次 pending 变更到 flush 触发，毫秒）。 */
    void debounceWaitMs(long millis) {
        this.debounceMs = Math.max(0L, millis);
    }

    /** flush 开始。 */
    void markFlushStart() {
        if (flushStartNanos < 0L) {
            flushStartNanos = System.nanoTime();
        }
    }

    /** 变更收集（pending 集合排空）结束。 */
    void markCollectEnd() {
        collectEndNanos = System.nanoTime();
    }

    /** 重定义引擎调用开始。 */
    void markEngineStart() {
        engineStartNanos = System.nanoTime();
    }

    /** 重定义引擎调用结束。 */
    void markEngineEnd() {
        engineEndNanos = System.nanoTime();
    }

    /** 插件刷新段开始（可多次调用，片段累加）。 */
    void markPluginStart() {
        if (pluginSegmentStartNanos < 0L) {
            pluginSegmentStartNanos = System.nanoTime();
        }
    }

    /** 插件刷新段结束（可多次调用，片段累加）。 */
    void markPluginEnd() {
        if (pluginSegmentStartNanos >= 0L) {
            pluginRefreshNanos += System.nanoTime() - pluginSegmentStartNanos;
            pluginSegmentStartNanos = -1L;
        }
    }

    /** 总耗时结束点（仅首次调用生效，保证状态文件、日志与 await 使用同一结束点）。 */
    void markTotalEnd() {
        if (totalEndNanos < 0L) {
            totalEndNanos = System.nanoTime();
        }
    }

    /** 记录安全门批量分析耗时（纳秒）。 */
    public void recordSafetyGate(long nanos) {
        safetyGateNanos += Math.max(0L, nanos);
    }

    /** 记录 Phase A 耗时（纳秒）。 */
    public void recordPhaseA(long nanos) {
        phaseANanos += Math.max(0L, nanos);
    }

    /** 记录 Phase B 耗时（纳秒）。 */
    public void recordPhaseB(long nanos) {
        phaseBNanos += Math.max(0L, nanos);
    }

    /** 记录 Phase C 耗时（纳秒）。 */
    public void recordPhaseC(long nanos) {
        phaseCNanos += Math.max(0L, nanos);
    }

    /** 记录单个插件刷新耗时（纳秒），同名插件累加。 */
    public void recordPlugin(String pluginName, long nanos) {
        if (pluginName == null || pluginName.isBlank()) {
            return;
        }
        long millis = Math.max(0L, nanos / 1_000_000L);
        pluginTimingsMs.merge(pluginName, millis, Long::sum);
    }

    /** 输出本次重载的耗时快照。 */
    public ReloadTimings snapshot() {
        long engineMs = engineStartNanos < 0L || engineEndNanos < 0L
                ? 0L : (engineEndNanos - engineStartNanos) / 1_000_000L;
        long collectMs = flushStartNanos < 0L || collectEndNanos < 0L
                ? 0L : (collectEndNanos - flushStartNanos) / 1_000_000L;
        long totalMs = flushStartNanos < 0L || totalEndNanos < 0L
                ? 0L : (totalEndNanos - flushStartNanos) / 1_000_000L;
        return new ReloadTimings(debounceMs, collectMs, engineMs,
                safetyGateNanos / 1_000_000L,
                phaseANanos / 1_000_000L,
                phaseBNanos / 1_000_000L,
                phaseCNanos / 1_000_000L,
                pluginRefreshNanos / 1_000_000L,
                totalMs, pluginTimingsMs);
    }
}
