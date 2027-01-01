package lab.watt.hotreload.core;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JBR（JetBrains Runtime）兼容性预检：在 agent 启动阶段对 JVM 启动参数做一次无副作用扫描，
 * 输出结构热更模式与 JVM 配置相关的风险提示。仅读取 {@code RuntimeMXBean#getInputArguments()}
 * 与系统属性，不调用任何 JFR API、不修改 VM 状态。
 *
 * <p>检测项：
 * <ul>
 *   <li>JBR 版本 / {@code -XX:+AllowEnhancedClassRedefinition} 是否开启（决定结构热更 / 方法体极速模式）</li>
 *   <li>JFR 启动参数（{@code -XX:StartFlightRecording} / {@code FlightRecorderOptions}）：JBR 开启 JFR 时可能禁用增强重定义</li>
 *   <li>GC（尤其 G1GC）与 CodeCache：JBR-7351 类 CodeCache 膨胀 / 类卸载风险</li>
 *   <li>IDEA debugger instrumenting agent / Async Stack Traces 启动参数冲突风险</li>
 *   <li>增强模式已开启但未加 {@code -XX:TieredStopAtLevel=1}：仅 Debug/INFO 级性能建议</li>
 * </ul>
 *
 * <p>预检结果由 {@link AgentBootstrap} 写入启动日志并经 {@code /status} 的 {@code warnings} 字段暴露。</p>
 */
public final class JbrPrecheck {

    /** 预检提示级别：WARN 需关注，INFO 为建议。 */
    public enum Level {
        WARN, INFO
    }

    /** 单条预检提示：级别 + 机器码（便于排查与文档对照）+ 中文消息。 */
    public record Warning(Level level, String code, String message) {
    }

    /** 预检结果：提示列表 + JBR / 增强开关 + 双运行模式标签。 */
    public record Result(List<Warning> warnings, boolean jbr, boolean enhanced, String runMode) {
        static Result empty() {
            return new Result(List.of(), false, false, "method-body");
        }
    }

    /** 运行模式：结构热更模式 / 方法体极速模式。 */
    public static final String MODE_STRUCTURE = "structure";
    public static final String MODE_METHOD_BODY = "method-body";

    private static final String ENHANCED_TOKEN = "AllowEnhancedClassRedefinition";
    private static final String TIERED_TOKEN = "TieredStopAtLevel";
    private static final String JFR_START = "StartFlightRecording";
    private static final String JFR_OPTIONS = "FlightRecorderOptions";
    private static final String JFR_ENABLE = "FlightRecorder";
    private static final String ASYNC_STACK_TOKEN = "UseAsyncStackTraces";
    private static final String CODECACHE_FLUSH = "UseCodeCacheFlushing";
    private static final String CODECACHE_SEGMENTED = "SegmentedCodeCache";
    private static final String CODECACHE_RESERVED = "ReservedCodeCacheSize";

    private static final AtomicReference<Result> LAST_RESULT = new AtomicReference<>();

    private JbrPrecheck() {
    }

    /**
     * 运行预检：读取当前 JVM 启动参数与系统属性（JBR 判定）。
     */
    public static Result run() {
        List<String> args;
        try {
            args = ManagementFactory.getRuntimeMXBean().getInputArguments();
        } catch (Throwable t) {
            args = List.of();
        }
        boolean jbr = isJetBrainsRuntime();
        return run(args, jbr);
    }

    /**
     * 纯函数预检：基于给定启动参数与 JBR 判定组装提示，便于单元测试。
     *
     * @param inputArgs 已去除模块路径等噪声的 JVM 启动参数字符串列表（如 {@code -XX:+AllowEnhancedClassRedefinition}）
     * @param jbr       当前 JVM 是否为 JetBrains Runtime
     */
    public static Result run(List<String> inputArgs, boolean jbr) {
        List<Warning> warnings = new ArrayList<>();
        List<String> args = inputArgs == null ? List.of() : inputArgs;

        boolean enhanced = hasEnhanced(args);
        boolean jfr = hasJfr(args);
        boolean g1 = isG1(args);
        boolean asyncOrIdeaAgent = hasAsyncStackTraces(args) || hasIdeaInstrumentingAgent(args);
        boolean tieredOne = hasTieredStopAtLevelOne(args);
        int reservedCodeCacheMb = reservedCodeCacheMb(args);

        // 非 JBR 却开启增强参数：参数会被忽略，仅支持方法体
        if (enhanced && !jbr) {
            warnings.add(new Warning(Level.WARN, "JBR_PRECHECK_NOT_JBR",
                    "检测到 -XX:+AllowEnhancedClassRedefinition，但当前 JVM 不是 JetBrains Runtime（JBR）："
                            + "该参数会被忽略，仅支持方法体热替换。请改用 JBR，或移除该参数进入方法体极速模式。"));
        }

        // JBR 但未开启增强：方法体极速模式
        if (jbr && !enhanced) {
            warnings.add(new Warning(Level.INFO, "JBR_PRECHECK_NO_ENHANCED",
                    "当前为 JBR，但未启用 -XX:+AllowEnhancedClassRedefinition：仅支持方法体热替换（方法体极速模式）。"
                            + "如需增删方法/字段、接口增删、首次修改父类，请启用该参数（结构热更模式）。"));
        }

        // JBR + 增强 + JFR：JBR 开启 JFR 时可能禁用增强重定义
        if (jbr && enhanced && jfr) {
            warnings.add(new Warning(Level.WARN, "JBR_PRECHECK_JFR",
                    "JBR 增强重定义 + JFR（-XX:StartFlightRecording / FlightRecorderOptions）组合："
                            + "JBR 在开启 JFR 时可能禁用增强类重定义。建议关闭 JFR，或改用方法体极速模式。"));
        }

        // JBR + 增强 + G1：JBR-7351 类 CodeCache/类卸载风险；
        // 已按建议配置 ReservedCodeCacheSize>=512m 且启用 UseCodeCacheFlushing 时视为已缓解，不再告警刷屏。
        boolean codeCacheMitigated = reservedCodeCacheMb >= 512 && hasUseCodeCacheFlushing(args);
        if (jbr && enhanced && g1 && !codeCacheMitigated) {
            warnings.add(new Warning(Level.WARN, "JBR_PRECHECK_CODECACHE",
                    "G1GC + JBR 增强重定义存在 JBR-7351 类 CodeCache / 类卸载风险：频繁结构重定义可能放大 CodeCache、"
                            + "触发类卸载与 JIT 重编译。建议 -XX:ReservedCodeCacheSize=512m 并启用 -XX:+UseCodeCacheFlushing。"));
        }

        // CodeCache 预留偏小
        if (jbr && enhanced && reservedCodeCacheMb > 0 && reservedCodeCacheMb <= 256) {
            warnings.add(new Warning(Level.WARN, "JBR_PRECHECK_CODECACHE_SIZE",
                    "ReservedCodeCacheSize 偏小（" + reservedCodeCacheMb + "m），增强重定义可能耗尽 CodeCache。"
                            + "建议调大到 512m 以上并配合 -XX:+UseCodeCacheFlushing。"));
        }

        // Async Stack Traces / IDEA Debug(JDWP) 调试模式冲突风险
        if (jbr && enhanced && asyncOrIdeaAgent) {
            warnings.add(new Warning(Level.WARN, "JBR_PRECHECK_ASYNC_STACK",
                    "检测到 Async Stack Traces（-XX:+UseAsyncStackTraces）或 IDEA Debug（JDWP）调试模式："
                            + "可能与 JBR 增强重定义冲突。建议关闭 Async Stack Traces 或使用 Run 模式运行，"
                            + "或改用方法体极速模式。"));
        }

        // 增强模式已开启但未加 TieredStopAtLevel=1：仅 Debug/INFO 性能建议
        if (jbr && enhanced && !tieredOne) {
            warnings.add(new Warning(Level.INFO, "JBR_PRECHECK_TIERED",
                    "增强重定义已启用但未加 -XX:TieredStopAtLevel=1：开发期建议加上以缓解 JIT drain 尾延迟"
                            + "（结构热更模式推荐参数组合：-XX:+AllowEnhancedClassRedefinition -XX:TieredStopAtLevel=1）。"));
        }

        String runMode = (jbr && enhanced) ? MODE_STRUCTURE : MODE_METHOD_BODY;
        Result result = new Result(List.copyOf(warnings), jbr, enhanced, runMode);
        LAST_RESULT.set(result);
        return result;
    }

    /** 返回最近一次 {@link #run()} 的结果；未运行过返回空结果。 */
    public static Result lastResult() {
        Result result = LAST_RESULT.get();
        return result == null ? Result.empty() : result;
    }

    // ------------------------------------------------------------------ 检测辅助（包内可见，供测试）

    static boolean hasEnhanced(List<String> args) {
        return containsToken(args, ENHANCED_TOKEN);
    }

    static boolean hasJfr(List<String> args) {
        for (String arg : args) {
            if (arg == null) {
                continue;
            }
            String lower = arg.toLowerCase(Locale.ROOT);
            if (lower.startsWith("-xx:" + JFR_START.toLowerCase(Locale.ROOT))
                    || lower.startsWith("-xx:" + JFR_OPTIONS.toLowerCase(Locale.ROOT))
                    || lower.startsWith("-xx:+" + JFR_ENABLE.toLowerCase(Locale.ROOT))
                    || lower.startsWith("-xx:" + JFR_ENABLE.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    static boolean hasTieredStopAtLevelOne(List<String> args) {
        for (String arg : args) {
            if (arg == null) {
                continue;
            }
            String lower = arg.toLowerCase(Locale.ROOT);
            if (lower.startsWith("-xx:" + TIERED_TOKEN.toLowerCase(Locale.ROOT))) {
                String value = arg.substring(arg.indexOf('=') + 1).trim();
                return "1".equals(value);
            }
        }
        return false;
    }

    static boolean hasAsyncStackTraces(List<String> args) {
        return containsToken(args, ASYNC_STACK_TOKEN);
    }

    static boolean hasIdeaInstrumentingAgent(List<String> args) {
        boolean ideaRt = false;
        for (String arg : args) {
            if (arg == null || !arg.startsWith("-javaagent:")) {
                continue;
            }
            String payload = arg.substring("-javaagent:".length()).toLowerCase(Locale.ROOT);
            if (payload.contains("instrument")) {
                return true;
            }
            // 注意：IDEA 普通 Run 也会带 -javaagent:idea_rt.jar（控制台/退出码支持），
            // 只有同时开启 JDWP 调试（Debug 模式）才视为 debugger instrumenting agent 冲突风险。
            if (payload.contains("idea_rt")) {
                ideaRt = true;
            }
        }
        return ideaRt && hasJdwp(args);
    }

    static boolean hasJdwp(List<String> args) {
        for (String arg : args) {
            if (arg == null) {
                continue;
            }
            String lower = arg.toLowerCase(Locale.ROOT);
            if (lower.contains("jdwp") || lower.contains("debugger")) {
                return true;
            }
        }
        return false;
    }

    static boolean isG1(List<String> args) {
        boolean disabled = false;
        boolean anyExplicitGc = false;
        boolean g1Selected = false;
        for (String arg : args) {
            if (arg == null) {
                continue;
            }
            String lower = arg.toLowerCase(Locale.ROOT);
            if (lower.equals("-xx:-useg1gc")) {
                disabled = true;
            }
            if (lower.contains("usezgc") || lower.contains("useserialgc") || lower.contains("useparallelgc")
                    || lower.contains("useg1gc") || lower.contains("useshenandoahgc")) {
                anyExplicitGc = true;
            }
            if (lower.contains("useg1gc")) {
                g1Selected = true;
            }
        }
        if (anyExplicitGc) {
            return g1Selected && !disabled;
        }
        // 未显式指定 GC：JDK 9+ 默认 G1
        return true;
    }

    /** 是否显式启用 -XX:+UseCodeCacheFlushing（若同时出现 -XX:-UseCodeCacheFlushing 则以最后一个为准）。 */
    static boolean hasUseCodeCacheFlushing(List<String> args) {
        boolean enabled = false;
        for (String arg : args) {
            if (arg == null) {
                continue;
            }
            String lower = arg.trim().toLowerCase(Locale.ROOT);
            if (lower.equals("-xx:+usecodecacheflushing")) {
                enabled = true;
            } else if (lower.equals("-xx:-usecodecacheflushing")) {
                enabled = false;
            }
        }
        return enabled;
    }

    /** 解析 ReservedCodeCacheSize（单位 m）；未配置或解析失败返回 0。 */
    static int reservedCodeCacheMb(List<String> args) {
        for (String arg : args) {
            if (arg == null || !arg.toLowerCase(Locale.ROOT).startsWith("-xx:" + CODECACHE_RESERVED.toLowerCase(Locale.ROOT))) {
                continue;
            }
            int eq = arg.indexOf('=');
            if (eq < 0) {
                continue;
            }
            return parseSizeMb(arg.substring(eq + 1).trim());
        }
        return 0;
    }

    private static int parseSizeMb(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        String digits = raw.replaceAll("[^0-9.]", "");
        try {
            double value = Double.parseDouble(digits);
            String unit = raw.replaceAll("[0-9.]", "").trim().toLowerCase(Locale.ROOT);
            if (unit.isEmpty() || unit.equals("k")) {
                return (int) Math.max(0, value / 1024.0);
            }
            if (unit.equals("g")) {
                return (int) (value * 1024.0);
            }
            return (int) value;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean containsToken(List<String> args, String token) {
        for (String arg : args) {
            if (arg != null && arg.contains(token)) {
                return true;
            }
        }
        return false;
    }

    static boolean isJetBrainsRuntime() {
        for (String key : new String[]{"java.vendor", "java.vm.name", "java.vm.version", "java.runtime.name"}) {
            String value = System.getProperty(key, "");
            if (value.toLowerCase(Locale.ROOT).contains("jetbrains")
                    || value.toLowerCase(Locale.ROOT).contains("jbr")) {
                return true;
            }
        }
        return false;
    }
}
