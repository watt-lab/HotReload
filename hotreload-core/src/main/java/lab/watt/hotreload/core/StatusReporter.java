package lab.watt.hotreload.core;

import lab.watt.hotreload.core.redefine.RedefinitionResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 把最近一次热重载结果写到状态文件（Properties 格式），供 IDEA 插件轮询展示状态与通知。
 *
 * <p>字段保持兼容：time / seq / status / mode / pid / redefined / resources / failed / hints；
 * 新增 {@code outcomes}：逐类结果条目，单行格式 {@code className|status|reason}，多项以 {@code "; "} 分隔
 * （status 为 applied / skipped / rejected），不含换行。</p>
 */
public final class StatusReporter {

    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final Object LOCK = new Object();

    private static volatile Path statusFile;
    private static volatile String mode = "standard";
    /** 启动阶段耗时摘要（agent 启动完成时写入），随每次状态文件更新一并落盘。 */
    private static volatile String startupTimings;
    /** JBR 预检运行模式：structure / method-body。 */
    private static volatile String runMode = "method-body";
    /** JBR 预检提示列表（单行拼接），随状态文件落盘并经 /status 暴露。 */
    private static volatile List<String> warnings = List.of();

    private StatusReporter() {
    }

    public static void configure(Path file, String redefinitionMode) {
        configure(file, redefinitionMode, "method-body", List.of());
    }

    /**
     * 配置状态文件、重定义模式、运行模式与 JBR 预检提示；运行模式与提示随状态文件一并落盘。
     */
    public static void configure(Path file, String redefinitionMode, String runMode, List<String> warnings) {
        statusFile = file;
        mode = redefinitionMode == null ? "standard" : redefinitionMode;
        StatusReporter.runMode = (runMode == null || runMode.isBlank()) ? "method-body" : runMode;
        StatusReporter.warnings = warnings == null ? List.of() : List.copyOf(warnings);
        write("started", List.of(), List.of(), List.of(), List.of(), List.of(), null);
    }

    /**
     * 记录启动阶段耗时摘要（配置/插件初始化/watch/control），随状态文件一并落盘并经 /status 暴露。
     */
    public static void setStartupTimings(String encoded) {
        startupTimings = (encoded == null || encoded.isBlank()) ? null : encoded;
    }

    public static void report(List<String> redefinedClasses, List<String> resources,
                              List<String> failed, List<String> hints) {
        report(redefinedClasses, resources, failed, hints, List.of(), null);
    }

    public static void report(List<String> redefinedClasses, List<String> resources,
                              List<String> failed, List<String> hints,
                              List<RedefinitionResult.Outcome> outcomes) {
        report(redefinedClasses, resources, failed, hints, outcomes, null);
    }

    /**
     * 带分阶段耗时的重载上报：{@code timings} 非空时写入 {@code timings.*} 属性，
     * 经 /status 的 lastReload.timings 暴露。
     */
    public static void report(List<String> redefinedClasses, List<String> resources,
                              List<String> failed, List<String> hints,
                              List<RedefinitionResult.Outcome> outcomes,
                              ReloadTimings timings) {
        String status = (failed == null || failed.isEmpty()) ? "reloaded" : "failed";
        write(status, redefinedClasses, resources, failed, hints, outcomes, timings);
    }

    private static void write(String status, List<String> redefined, List<String> resources,
                              List<String> failed, List<String> hints,
                              List<RedefinitionResult.Outcome> outcomes,
                              ReloadTimings timings) {
        Path file = statusFile;
        if (file == null) {
            return;
        }
        synchronized (LOCK) {
            Properties properties = new Properties();
            properties.setProperty("time", String.valueOf(System.currentTimeMillis()));
            properties.setProperty("seq", String.valueOf(SEQUENCE.incrementAndGet()));
            properties.setProperty("status", status);
            properties.setProperty("mode", mode);
            properties.setProperty("pid", String.valueOf(ProcessHandle.current().pid()));
            properties.setProperty("redefined", String.join(",", safe(redefined)));
            properties.setProperty("resources", String.join(",", safe(resources)));
            properties.setProperty("failed", String.join("; ", safe(failed)));
            properties.setProperty("hints", String.join("; ", safe(hints)));
            properties.setProperty("outcomes", formatOutcomes(outcomes));
            properties.setProperty("runMode", runMode);
            properties.setProperty("warnings", String.join("; ", warnings));
            if (timings != null) {
                timings.store(properties);
            }
            String startup = startupTimings;
            if (startup != null) {
                properties.setProperty("startupTimings", startup);
            }
            try {
                Path absolute = file.toAbsolutePath();
                Path parent = absolute.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Path tmp = absolute.resolveSibling(absolute.getFileName() + ".tmp");
                try (var writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                    properties.store(writer, null);
                }
                Files.move(tmp, absolute, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                HotReloadLog.warn("cannot write status file " + file + ": " + e);
            }
        }
    }

    private static String formatOutcomes(List<RedefinitionResult.Outcome> outcomes) {
        if (outcomes == null || outcomes.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>(outcomes.size());
        for (RedefinitionResult.Outcome outcome : outcomes) {
            if (outcome == null) {
                continue;
            }
            parts.add(cleanField(outcome.className()) + "|" + cleanField(outcome.status()) + "|"
                    + cleanField(outcome.reason()));
        }
        return String.join("; ", parts);
    }

    /**
     * 清理为单行且不包含字段分隔符：换行转空格，竖线/分号替换为斜杠/逗号。
     */
    private static String cleanField(String value) {
        if (value == null) {
            return "";
        }
        return value.replace('\r', ' ').replace('\n', ' ')
                .replace('|', '/')
                .replace(';', ',')
                .trim();
    }

    private static List<String> safe(List<String> values) {
        return values == null ? List.of() : values;
    }
}
