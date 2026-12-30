package lab.watt.hotreload.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * 配置来源优先级：内置默认值 < classpath 下的 hotreload.properties < -Dhotreload.* 系统属性。
 */
public final class HotReloadConfig {

    public static final String RESOURCE = "hotreload.properties";

    private static final String KEY_WATCH = "hotreload.watch";
    private static final String KEY_AUTO_WATCH_CLASSPATH = "hotreload.auto-watch-classpath";
    private static final String KEY_DEBOUNCE = "hotreload.debounce";
    private static final String KEY_LOG_LEVEL = "hotreload.log-level";
    private static final String KEY_LOG_FILE = "hotreload.log-file";

    private final Properties properties;

    private HotReloadConfig(Properties properties) {
        this.properties = properties;
    }

    public static HotReloadConfig load() {
        Properties merged = new Properties();
        merged.setProperty(KEY_AUTO_WATCH_CLASSPATH, "true");
        merged.setProperty(KEY_DEBOUNCE, "400");
        merged.setProperty(KEY_LOG_LEVEL, "INFO");

        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) {
            loader = HotReloadConfig.class.getClassLoader();
        }
        try (InputStream in = loader.getResourceAsStream(RESOURCE)) {
            if (in != null) {
                merged.load(in);
            }
        } catch (IOException e) {
            HotReloadLog.warn("failed to read " + RESOURCE + ": " + e);
        }

        for (String key : System.getProperties().stringPropertyNames()) {
            if (key.startsWith("hotreload.")) {
                merged.setProperty(key, System.getProperty(key));
            }
        }
        return new HotReloadConfig(merged);
    }

    public String get(String key) {
        return properties.getProperty(key);
    }

    /**
     * 显式配置的监听目录，支持逗号或分号分隔；相对路径基于启动目录解析。
     */
    public List<Path> resolveWatchPaths() {
        List<Path> paths = new ArrayList<>();
        String raw = properties.getProperty(KEY_WATCH, "");
        for (String part : raw.split("[,;]")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                paths.add(Paths.get(trimmed).toAbsolutePath().normalize());
            }
        }
        return paths;
    }

    public boolean autoWatchClasspath() {
        return Boolean.parseBoolean(properties.getProperty(KEY_AUTO_WATCH_CLASSPATH, "true"));
    }

    public long debounceMillis() {
        try {
            return Math.max(50L, Long.parseLong(properties.getProperty(KEY_DEBOUNCE, "400").trim()));
        } catch (NumberFormatException e) {
            return 400L;
        }
    }

    public String logLevel() {
        return properties.getProperty(KEY_LOG_LEVEL, "INFO");
    }

    public Path logFile() {
        String raw = properties.getProperty(KEY_LOG_FILE, "").trim();
        return raw.isEmpty() ? null : Paths.get(raw);
    }

    /**
     * 逐项覆盖后的配置快照，供插件读取。
     */
    public Map<String, String> asMap() {
        Map<String, String> map = new LinkedHashMap<>();
        for (String key : properties.stringPropertyNames()) {
            map.put(key, properties.getProperty(key));
        }
        return map;
    }
}
