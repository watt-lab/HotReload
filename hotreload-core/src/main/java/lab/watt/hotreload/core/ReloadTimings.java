package lab.watt.hotreload.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * 单次热重载的分阶段耗时（毫秒）：防抖等待、变更收集、重定义引擎（安全门分析、两阶段 Phase A/B/C）、
 * 插件刷新与总耗时；插件刷新另有逐插件明细。
 *
 * <p>由 {@link ReloadTimingTracker} 采集，写入状态文件（{@code timings.*} 前缀属性），
 * 并经 /status 的 {@code lastReload.timings} 暴露给外部工具。</p>
 */
public final class ReloadTimings {

    /** 状态文件属性前缀（如 {@code timings.total}）。 */
    public static final String KEY_PREFIX = "timings.";

    private final long debounceMs;
    private final long collectMs;
    private final long engineMs;
    private final long safetyGateMs;
    private final long phaseAMs;
    private final long phaseBMs;
    private final long phaseCMs;
    private final long pluginRefreshMs;
    private final long totalMs;
    private final Map<String, Long> pluginTimings;

    ReloadTimings(long debounceMs, long collectMs, long engineMs, long safetyGateMs,
                         long phaseAMs, long phaseBMs, long phaseCMs, long pluginRefreshMs,
                         long totalMs, Map<String, Long> pluginTimings) {
        this.debounceMs = debounceMs;
        this.collectMs = collectMs;
        this.engineMs = engineMs;
        this.safetyGateMs = safetyGateMs;
        this.phaseAMs = phaseAMs;
        this.phaseBMs = phaseBMs;
        this.phaseCMs = phaseCMs;
        this.pluginRefreshMs = pluginRefreshMs;
        this.totalMs = totalMs;
        this.pluginTimings = Collections.unmodifiableMap(new LinkedHashMap<>(pluginTimings));
    }

    /** 全零耗时（尚无有效数据时使用）。 */
    public static ReloadTimings empty() {
        return new ReloadTimings(0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, Map.of());
    }

    public long debounceMs() {
        return debounceMs;
    }

    public long collectMs() {
        return collectMs;
    }

    /** 重定义引擎总耗时（含安全门分析、Phase A/B/C 与单阶段提交）。 */
    public long engineMs() {
        return engineMs;
    }

    /** 结构变更安全门批量分析耗时（两阶段提交时内含于 Phase A 之前）。 */
    public long safetyGateMs() {
        return safetyGateMs;
    }

    /** 两阶段 Phase A（骨架提交）耗时；单阶段重载为 0。 */
    public long phaseAMs() {
        return phaseAMs;
    }

    /** 两阶段 Phase B（存量实例字段补齐）耗时；单阶段重载为 0。 */
    public long phaseBMs() {
        return phaseBMs;
    }

    /** 两阶段 Phase C（最终字节提交）耗时；单阶段重载为 0。 */
    public long phaseCMs() {
        return phaseCMs;
    }

    /** 插件刷新与重定义后处理（静态/枚举/JDK 缓存刷新、插件回调）耗时。 */
    public long pluginRefreshMs() {
        return pluginRefreshMs;
    }

    public long totalMs() {
        return totalMs;
    }

    /** 逐插件刷新耗时（插件名 -> 毫秒），按首次出现顺序。 */
    public Map<String, Long> pluginTimings() {
        return pluginTimings;
    }

    /** 写入状态文件属性（{@code timings.*} 前缀），供 StatusReporter 落盘。 */
    public void store(Properties properties) {
        properties.setProperty(KEY_PREFIX + "debounce", String.valueOf(debounceMs));
        properties.setProperty(KEY_PREFIX + "collect", String.valueOf(collectMs));
        properties.setProperty(KEY_PREFIX + "engine", String.valueOf(engineMs));
        properties.setProperty(KEY_PREFIX + "safetyGate", String.valueOf(safetyGateMs));
        properties.setProperty(KEY_PREFIX + "phaseA", String.valueOf(phaseAMs));
        properties.setProperty(KEY_PREFIX + "phaseB", String.valueOf(phaseBMs));
        properties.setProperty(KEY_PREFIX + "phaseC", String.valueOf(phaseCMs));
        properties.setProperty(KEY_PREFIX + "plugins", String.valueOf(pluginRefreshMs));
        properties.setProperty(KEY_PREFIX + "total", String.valueOf(totalMs));
        if (!pluginTimings.isEmpty()) {
            properties.setProperty(KEY_PREFIX + "pluginCount", String.valueOf(pluginTimings.size()));
            properties.setProperty(KEY_PREFIX + "pluginNames", String.join(",", pluginTimings.keySet()));
            properties.setProperty(KEY_PREFIX + "pluginTimes",
                    String.join(",", pluginTimings.values().stream().map(String::valueOf).toList()));
        }
    }

    /** 从状态文件属性解析；无 {@code timings.total} 属性时返回 null。 */
    public static ReloadTimings load(Properties properties) {
        if (properties == null || properties.getProperty(KEY_PREFIX + "total") == null) {
            return null;
        }
        Map<String, Long> pluginTimings = new LinkedHashMap<>();
        String names = properties.getProperty(KEY_PREFIX + "pluginNames", "");
        String times = properties.getProperty(KEY_PREFIX + "pluginTimes", "");
        if (!names.isEmpty() && !times.isEmpty()) {
            String[] nameParts = names.split(",");
            String[] timeParts = times.split(",");
            int count = Math.min(nameParts.length, timeParts.length);
            for (int i = 0; i < count; i++) {
                try {
                    pluginTimings.put(nameParts[i].trim(), Long.parseLong(timeParts[i].trim()));
                } catch (NumberFormatException ignored) {
                    // 单个插件条目损坏时忽略，不影响其余阶段数据
                }
            }
        }
        return new ReloadTimings(parseLong(properties, KEY_PREFIX + "debounce"),
                parseLong(properties, KEY_PREFIX + "collect"),
                parseLong(properties, KEY_PREFIX + "engine"),
                parseLong(properties, KEY_PREFIX + "safetyGate"),
                parseLong(properties, KEY_PREFIX + "phaseA"),
                parseLong(properties, KEY_PREFIX + "phaseB"),
                parseLong(properties, KEY_PREFIX + "phaseC"),
                parseLong(properties, KEY_PREFIX + "plugins"),
                parseLong(properties, KEY_PREFIX + "total"),
                pluginTimings);
    }

    private static long parseLong(Properties properties, String key) {
        String raw = properties.getProperty(key, "0").trim();
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /** 人读摘要（日志用）。 */
    public String summary() {
        StringBuilder sb = new StringBuilder(128);
        sb.append("total=").append(totalMs).append("ms")
                .append(" (debounce=").append(debounceMs)
                .append("ms, collect=").append(collectMs)
                .append("ms, engine=").append(engineMs)
                .append("ms [safetyGate=").append(safetyGateMs)
                .append("ms, phaseA=").append(phaseAMs)
                .append("ms, phaseB=").append(phaseBMs)
                .append("ms, phaseC=").append(phaseCMs)
                .append("ms], plugins=").append(pluginRefreshMs).append("ms)");
        if (!pluginTimings.isEmpty()) {
            sb.append(", pluginTimings=");
            boolean first = true;
            for (Map.Entry<String, Long> entry : pluginTimings.entrySet()) {
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(entry.getKey()).append('=').append(entry.getValue()).append("ms");
            }
        }
        return sb.toString();
    }
}
