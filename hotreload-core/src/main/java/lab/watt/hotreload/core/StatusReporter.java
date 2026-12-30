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

    private StatusReporter() {
    }

    public static void configure(Path file, String redefinitionMode) {
        statusFile = file;
        mode = redefinitionMode == null ? "standard" : redefinitionMode;
        write("started", List.of(), List.of(), List.of(), List.of(), List.of());
    }

    public static void report(List<String> redefinedClasses, List<String> resources,
                              List<String> failed, List<String> hints) {
        report(redefinedClasses, resources, failed, hints, List.of());
    }

    public static void report(List<String> redefinedClasses, List<String> resources,
                              List<String> failed, List<String> hints,
                              List<RedefinitionResult.Outcome> outcomes) {
        String status = (failed == null || failed.isEmpty()) ? "reloaded" : "failed";
        write(status, redefinedClasses, resources, failed, hints, outcomes);
    }

    private static void write(String status, List<String> redefined, List<String> resources,
                              List<String> failed, List<String> hints,
                              List<RedefinitionResult.Outcome> outcomes) {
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
