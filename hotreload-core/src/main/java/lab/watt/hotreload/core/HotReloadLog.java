package lab.watt.hotreload.core;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * 轻量日志：控制台 + 可选文件，避免引入日志框架依赖，保证在 premain 阶段可用。
 */
public final class HotReloadLog {

    public enum Level {
        DEBUG, INFO, WARN, ERROR
    }

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final String ANSI_RESET = "\u001b[0m";
    private static final String ANSI_CYAN = "\u001b[36m";
    private static final String ANSI_GRAY = "\u001b[90m";
    private static final boolean COLOR_ENABLED = detectColor();

    private static volatile Level threshold = Level.INFO;
    private static volatile PrintWriter fileWriter;

    private HotReloadLog() {
    }

    public static void init(String level, Path logFile) {
        Level parsed = Level.INFO;
        if (level != null && !level.isBlank()) {
            try {
                parsed = Level.valueOf(level.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                // 未知级别时保持 INFO
            }
        }
        threshold = parsed;
        if (logFile != null) {
            try {
                Path parent = logFile.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                fileWriter = new PrintWriter(Files.newBufferedWriter(logFile, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND), true);
            } catch (IOException e) {
                System.err.println("[HotReload] cannot open log file " + logFile + ": " + e);
            }
        }
    }

    public static boolean isDebugEnabled() {
        return threshold.ordinal() <= Level.DEBUG.ordinal();
    }

    public static void debug(String message) {
        write(Level.DEBUG, message, null);
    }

    public static void info(String message) {
        write(Level.INFO, message, null);
    }

    public static void warn(String message) {
        write(Level.WARN, message, null);
    }

    public static void warn(String message, Throwable t) {
        write(Level.WARN, message, t);
    }

    public static void error(String message, Throwable t) {
        write(Level.ERROR, message, t);
    }

    private static void write(Level level, String message, Throwable t) {
        if (level.ordinal() < threshold.ordinal()) {
            return;
        }
        String time = TIME_FORMAT.format(LocalDateTime.now());
        String thread = Thread.currentThread().getName();
        StringBuilder plain = new StringBuilder(128);
        plain.append("[HotReload] ")
                .append(time)
                .append(' ').append(level)
                .append(" [").append(thread).append("] ")
                .append(message);
        if (t != null) {
            plain.append(" -> ").append(t.getClass().getName()).append(": ").append(t.getMessage());
        }
        String text = plain.toString();
        String consoleText = COLOR_ENABLED
                ? ANSI_CYAN + "[HotReload]" + ANSI_RESET + ' '
                + ANSI_GRAY + time + ANSI_RESET + ' '
                + levelColor(level) + level + ANSI_RESET
                + " [" + thread + "] " + message
                + (t != null ? " -> " + t.getClass().getName() + ": " + t.getMessage() : "")
                : text;
        if (level.ordinal() >= Level.WARN.ordinal()) {
            System.err.println(consoleText);
        } else {
            System.out.println(consoleText);
        }
        PrintWriter writer = fileWriter;
        if (writer != null) {
            writer.println(text);
            if (t != null) {
                t.printStackTrace(writer);
            }
        }
    }

    private static String levelColor(Level level) {
        return switch (level) {
            case DEBUG -> ANSI_GRAY;
            case INFO -> "\u001b[32m";
            case WARN -> "\u001b[33m";
            case ERROR -> "\u001b[1;31m";
        };
    }

    private static boolean detectColor() {
        String property = System.getProperty("hotreload.color", "").trim();
        if ("false".equalsIgnoreCase(property) || "never".equalsIgnoreCase(property)) {
            return false;
        }
        if ("true".equalsIgnoreCase(property) || "always".equalsIgnoreCase(property)) {
            return true;
        }
        if (System.getenv("NO_COLOR") != null) {
            return false;
        }
        String term = System.getenv("TERM");
        if (term != null && "dumb".equalsIgnoreCase(term)) {
            return false;
        }
        return System.console() != null;
    }
}
