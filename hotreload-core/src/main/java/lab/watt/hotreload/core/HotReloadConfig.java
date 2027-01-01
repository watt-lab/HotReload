package lab.watt.hotreload.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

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
    private static final String KEY_STATUS_FILE = "hotreload.status-file";
    private static final String KEY_CONTROL_PORT = "hotreload.control-port";
    private static final String KEY_CONTROL_TOKEN = "hotreload.control-token";
    private static final String KEY_LIVE_RELOAD_PORT = "hotreload.live-reload-port";
    private static final String KEY_RESET_STATIC = "hotreload.reset-statics";
    private static final String KEY_FATJAR = "hotreload.fatjar";
    private static final String KEY_FAST_RESTART = "hotreload.fast-restart";
    private static final String KEY_BUILD_MARKER = "hotreload.build-marker";
    private static final String KEY_DEPS_DIR = "hotreload.deps-dir";
    private static final String KEY_DISABLED_PLUGINS = "hotreload.disabled-plugins";
    private static final String KEY_STALL_TIMEOUT = "hotreload.stall-timeout-ms";
    private static final String KEY_PERF_LOG = "hotreload.perf-log";
    private static final String KEY_SLOW_PLUGIN_MS = "hotreload.slow-plugin-ms";
    private static final String KEY_EXTRA_CLASSPATH = "hotreload.extra-classpath";
    private static final String KEY_WATCH_RESOURCES = "hotreload.watch-resources";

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
     * 热重载状态输出文件（供 IDEA 插件读取展示）；为空表示不输出。
     */
    public Path statusFile() {
        String raw = properties.getProperty(KEY_STATUS_FILE, "").trim();
        return raw.isEmpty() ? null : Paths.get(raw);
    }

    /**
     * 类重定义后是否连未变更的静态字段也一并重置为初始值（默认 false，只更新变更字段）。
     */
    public boolean resetStatics() {
        return Boolean.parseBoolean(properties.getProperty(KEY_RESET_STATIC, "false"));
    }

    /**
     * 本地 HTTP 控制接口端口（hotreload.control-port），仅绑定 127.0.0.1；0 表示关闭，默认 0 不在未配置时开端口。
     */
    public int controlPort() {
        String raw = properties.getProperty(KEY_CONTROL_PORT, "0").trim();
        if (raw.isEmpty()) {
            return 0;
        }
        try {
            int port = Integer.parseInt(raw);
            if (port == 0) {
                return 0;
            }
            if (port > 0 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException ignored) {
            // 落到下方警告
        }
        HotReloadLog.warn("invalid " + KEY_CONTROL_PORT + " value: " + raw + ", control endpoint disabled");
        return 0;
    }

    /**
     * 简单版 LiveReload 浏览器自动刷新端口（hotreload.live-reload-port），仅绑定 127.0.0.1；
     * 0 表示关闭，默认 0 不在未配置时开端口。
     */
    public int liveReloadPort() {
        String raw = properties.getProperty(KEY_LIVE_RELOAD_PORT, "0").trim();
        if (raw.isEmpty()) {
            return 0;
        }
        try {
            int port = Integer.parseInt(raw);
            if (port == 0) {
                return 0;
            }
            if (port > 0 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException ignored) {
            // 落到下方警告
        }
        HotReloadLog.warn("invalid " + KEY_LIVE_RELOAD_PORT + " value: " + raw + ", live reload disabled");
        return 0;
    }

    /**
     * 本地控制接口写入类请求的访问令牌（hotreload.control-token）：非空时 /reload、/invoke、/groovy、/sql/clear
     * 需携带请求头 {@code X-HotReload-Token}；为空表示不校验。
     */
    public String controlToken() {
        String raw = properties.getProperty(KEY_CONTROL_TOKEN, "");
        return raw == null ? "" : raw.trim();
    }

    /**
     * 显式指定的 Spring Boot fat-jar 路径（hotreload.fatjar）；为空表示自动从 java.class.path 探测。
     * 相对路径基于启动目录解析。
     */
    public Path fatJarPath() {
        String raw = properties.getProperty(KEY_FATJAR, "").trim();
        return raw.isEmpty() ? null : Paths.get(raw).toAbsolutePath().normalize();
    }

    /**
     * 热重载失败且必须重启（改父类/接口被拒、结构变更被拒、不可重定义等）时，是否自动执行应用内快速重启；
     * 默认 true，false 关闭。
     */
    public boolean fastRestart() {
        return Boolean.parseBoolean(properties.getProperty(KEY_FAST_RESTART, "true").trim());
    }

    /**
     * 构建完成 marker 文件路径（hotreload.build-marker）；为空表示不启用。
     * 构建工具在编译结束后写入或更新该文件，HotReload 检测到其 mtime 变化后立即结束防抖并 flush 当前变更。
     * 相对路径基于启动目录解析。
     */
    public Path buildMarkerPath() {
        String raw = properties.getProperty(KEY_BUILD_MARKER, "").trim();
        return raw.isEmpty() ? null : Paths.get(raw).toAbsolutePath().normalize();
    }

    /**
     * 新依赖 jar 投递目录（hotreload.deps-dir）：目录中新出现的 .jar 追加到 system class loader 搜索路径；
     * 为空表示关闭。
     */
    public Path depsDir() {
        String raw = properties.getProperty(KEY_DEPS_DIR, "").trim();
        return raw.isEmpty() ? null : Paths.get(raw).toAbsolutePath().normalize();
    }

    /**
     * 禁用的插件名集合（hotreload.disabled-plugins，逗号或分号分隔，trim 后转小写）；
     * 未配置、空值或仅含空项时返回空集。
     */
    public Set<String> disabledPlugins() {
        return parseDisabledPluginNames(properties.getProperty(KEY_DISABLED_PLUGINS, ""));
    }

    /**
     * 解析逗号/分号分隔的插件名列表：逐项 trim 并转小写，忽略空项与非法项（含空白字符的项）。
     */
    public static Set<String> parseDisabledPluginNames(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> names = new LinkedHashSet<>();
        for (String part : raw.split("[,;]")) {
            String name = part.trim().toLowerCase(Locale.ROOT);
            if (name.isEmpty()) {
                continue;
            }
            boolean valid = true;
            for (int i = 0; i < name.length(); i++) {
                if (Character.isWhitespace(name.charAt(i))) {
                    valid = false;
                    break;
                }
            }
            if (valid) {
                names.add(name);
            }
        }
        return names.isEmpty() ? Set.of() : Collections.unmodifiableSet(names);
    }

    /**
     * 单次重载超过该毫秒数仍未结束时，卡顿 watchdog 输出一次全线程栈（默认 15000，
     * 0 表示关闭 watchdog）。仅诊断，不中断重载。
     */
    public long stallTimeoutMs() {
        long fallback = 15000L;
        String raw = properties.getProperty(KEY_STALL_TIMEOUT, "15000").trim();
        try {
            long parsed = Long.parseLong(raw);
            return parsed > 0 ? parsed : 0L;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * 是否输出详细分阶段耗时（hotreload.perf-log=true）；默认 false，仅输出 INFO 摘要。
     */
    public boolean perfLog() {
        return Boolean.parseBoolean(properties.getProperty(KEY_PERF_LOG, "false").trim());
    }

    /**
     * 单个插件刷新耗时超过该毫秒数时输出 WARN（hotreload.slow-plugin-ms，默认 500，0 表示不判定）。
     */
    public long slowPluginThresholdMs() {
        long fallback = 500L;
        String raw = properties.getProperty(KEY_SLOW_PLUGIN_MS, "500").trim();
        try {
            long parsed = Long.parseLong(raw);
            return parsed >= 0 ? parsed : 0L;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * 类路径覆盖目录（hotreload.extra-classpath，逗号或分号分隔）：已加载类来自 jar/fat-jar
     * BOOT-INF/lib/原始 classpath 时，覆盖目录存在同名 .class 则优先使用覆盖目录字节进行重定义、
     * 安全门与未变摘要判断；覆盖目录同时纳入监听并触发重载。相对路径基于启动目录解析。
     */
    public List<Path> extraClasspath() {
        return parsePathList(properties.getProperty(KEY_EXTRA_CLASSPATH, ""));
    }

    /**
     * 监听的外部资源目录（hotreload.watch-resources，逗号或分号分隔）：目录中资源文件变化触发
     * 资源刷新流程（Thymeleaf/FreeMarker/静态资源/配置读取最新内容后触发现有刷新事件）。
     * 相对路径基于启动目录解析。
     */
    public List<Path> watchResources() {
        return parsePathList(properties.getProperty(KEY_WATCH_RESOURCES, ""));
    }

    /**
     * 解析逗号/分号分隔的路径列表：逐项 trim，忽略空项，转绝对路径并规范化。
     */
    private static List<Path> parsePathList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<Path> paths = new ArrayList<>();
        for (String part : raw.split("[,;]")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                paths.add(Paths.get(trimmed).toAbsolutePath().normalize());
            }
        }
        return paths;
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
