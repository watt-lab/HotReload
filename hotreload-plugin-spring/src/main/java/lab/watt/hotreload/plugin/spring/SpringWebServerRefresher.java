package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Spring Boot Web 端口热切换器：配置文件（properties / yml / yaml）中的 {@code server.port}
 * 变更为新的合法端口时，热切换当前运行中的嵌入式 Tomcat 监听端口，无需重启进程。
 *
 * <p>实现方式（方案 A：Tomcat Connector 热切）：</p>
 * <ol>
 *     <li>解析变更的配置文件，取出 {@code server.port}（以及可选的 {@code server.address}），
 *     没有该键或端口非法（含 0 随机端口）时直接跳过；</li>
 *     <li>遍历 {@link SpringContextRegistry#getActiveContexts()}，通过反射读取
 *     {@code ServletWebServerApplicationContext.webServer} 字段（兼容 Spring Boot 3.x 的
 *     {@code org.springframework.boot.web.servlet.context} 与 Spring Boot 4.x 的
 *     {@code org.springframework.boot.web.server.servlet.context}）；</li>
 *     <li>对 Tomcat 的 {@code TomcatWebServer} 反射取得 {@code Tomcat} 与 {@code Connector}，
 *     依次 {@code stop() → setPort(newPort) → start()}；启动失败时停止并还原旧端口，保持旧服务可用；</li>
 *     <li>切换成功后把新端口写入上下文 Environment 的最高优先级属性源（若已被
 *     {@link SpringConfigRefresher} 写入则跳过），便于后续配置读取一致。</li>
 * </ol>
 *
 * <p>非 Tomcat 或方案 A 不适用时走方案 B（重建 WebServer）：</p>
 * <ol>
 *     <li>先按旧 WebServer 的 {@code getPort()} 判断是否已经是目标端口；</li>
 *     <li>优先反射调用上下文上的 {@code createWebServer()}（仅当它返回 WebServer 时可用）；
 *     Spring Boot 2/3/4 的 {@code ServletWebServerApplicationContext.createWebServer()} 实际为
 *     {@code private void} 且以 {@code webServer == null && servletContext == null} 为前提，
 *     运行中无法再创建新对象，因此改用反射调用 {@code getWebServerFactory()} 与
 *     {@code getWebServer(ServletContextInitializer...)}（初始器取上下文的 {@code getSelfInitializer()}）；</li>
 *     <li>重建前先把新 {@code server.port} 写入上下文 Environment，使新建的 WebServer 读取新端口；</li>
 *     <li>{@code newServer.start()} 成功后停止旧 WebServer（异常忽略）、反射写回 {@code webServer} 字段，
 *     并尽力发布 {@code ServletWebServerInitializedEvent}；启动失败则停止新 server、回滚 Environment 并保留旧 server。</li>
 * </ol>
 *
 * <p>非 Spring Boot Web 上下文、无 {@code webServer}、既非 Tomcat 又无法重建或无需变更时
 * 安全跳过；单个上下文 / Connector 的异常全部隔离并记录日志，不抛到插件主流程。</p>
 */
final class SpringWebServerRefresher {

    private static final String SERVER_PORT_KEY = "server.port";
    private static final String SERVER_ADDRESS_KEY = "server.address";
    private static final String WEB_SERVER_FIELD = "webServer";
    private static final String ENV_SOURCE_PREFIX = "hotreload:web-server:";
    private static final String CREATE_WEB_SERVER_METHOD = "createWebServer";
    private static final String GET_WEB_SERVER_FACTORY_METHOD = "getWebServerFactory";
    private static final String GET_WEB_SERVER_METHOD = "getWebServer";
    private static final String GET_SELF_INITIALIZER_METHOD = "getSelfInitializer";
    private static final String[] WEB_SERVER_INITIALIZED_EVENT_CLASSES = {
            "org.springframework.boot.web.server.servlet.context.ServletWebServerInitializedEvent",
            "org.springframework.boot.web.servlet.context.ServletWebServerInitializedEvent"
    };

    private SpringWebServerRefresher() {
    }

    /**
     * 资源变更事件入口：路径集合中存在配置文件且包含合法的新 {@code server.port} 时，
     * 为每个活跃的 Spring Boot Web 上下文热切换监听端口；否则安全返回。
     */
    static void refresh(Collection<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return;
        }
        List<ParsedConfig> configs = new ArrayList<>();
        for (Path path : paths) {
            try {
                if (path == null) {
                    continue;
                }
                Path fileNamePath = path.getFileName();
                String fileName = fileNamePath == null ? "" : fileNamePath.toString();
                String lowerName = fileName.toLowerCase(Locale.ROOT);
                if (!(lowerName.endsWith(".properties") || lowerName.endsWith(".yml")
                        || lowerName.endsWith(".yaml")) || !Files.isRegularFile(path)) {
                    continue;
                }
                List<Map<String, String>> documents = SpringConfigFileParser.loadDocuments(path, lowerName);
                if (documents != null) {
                    configs.add(new ParsedConfig(fileName, documents));
                }
            } catch (Throwable t) {
                Throwable cause = SpringConfigFileParser.unwrap(t);
                HotReloadLog.warn("[spring] cannot parse config file " + path + ": "
                        + SpringConfigFileParser.formatFailure(t), cause);
            }
        }
        if (configs.isEmpty()) {
            return;
        }
        List<ConfigurableApplicationContext> contexts = SpringContextRegistry.getActiveContexts();
        if (contexts.isEmpty()) {
            HotReloadLog.debug("[spring] no active Spring context, web server port refresh skipped");
            return;
        }
        for (ParsedConfig parsed : configs) {
            for (ConfigurableApplicationContext context : contexts) {
                try {
                    ConfigurableEnvironment environment = context.getEnvironment();
                    Map<String, String> values = SpringConfigFileParser.effectiveValues(parsed.documents,
                            environment.getActiveProfiles(), environment.getDefaultProfiles());
                    PortConfig config = buildPortConfig(parsed.fileName, values);
                    if (config != null) {
                        refreshContext(context, config);
                    }
                } catch (Throwable t) {
                    Throwable cause = SpringConfigFileParser.unwrap(t);
                    HotReloadLog.warn("[spring] web server port refresh failed for context "
                            + safeName(context) + ": " + SpringConfigFileParser.formatFailure(t), cause);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 配置解析
    // ------------------------------------------------------------------

    /**
     * 解析单个配置文件中的 {@code server.port}。非配置资源、文件不存在、缺少该键或端口非法时返回 null。
     */
    static PortConfig parsePortConfig(Path path) {
        if (path == null) {
            return null;
        }
        Path fileNamePath = path.getFileName();
        String fileName = fileNamePath == null ? "" : fileNamePath.toString();
        String lowerName = fileName.toLowerCase(Locale.ROOT);
        if (!(lowerName.endsWith(".properties") || lowerName.endsWith(".yml") || lowerName.endsWith(".yaml"))) {
            return null;
        }
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try {
            List<Map<String, String>> documents = SpringConfigFileParser.loadDocuments(path, lowerName);
            if (documents == null) {
                return null;
            }
            Map<String, String> values = SpringConfigFileParser.effectiveValues(documents, null, null);
            return buildPortConfig(fileName, values);
        } catch (Throwable t) {
            Throwable cause = SpringConfigFileParser.unwrap(t);
            HotReloadLog.warn("[spring] cannot parse config file " + path + ": "
                    + SpringConfigFileParser.formatFailure(t), cause);
            return null;
        }
    }

    private static PortConfig buildPortConfig(String fileName, Map<String, String> values) {
        String rawPort = values.get(SERVER_PORT_KEY);
        if (rawPort == null || rawPort.isBlank()) {
            return null;
        }
        String trimmedPort = rawPort.trim();
        int port;
        try {
            port = Integer.parseInt(trimmedPort);
        } catch (NumberFormatException e) {
            HotReloadLog.warn("[spring] invalid server.port '" + trimmedPort + "' in " + fileName
                    + ", port hot switch skipped");
            return null;
        }
        if (port == 0) {
            HotReloadLog.debug("[spring] server.port=0 (random port) in " + fileName
                    + " is not supported for hot switch, skipped");
            return null;
        }
        if (port < 1 || port > 65535) {
            HotReloadLog.warn("[spring] out-of-range server.port " + port + " in " + fileName
                    + ", port hot switch skipped");
            return null;
        }
        String address = values.get(SERVER_ADDRESS_KEY);
        if (address != null) {
            address = address.trim();
            if (address.isEmpty()) {
                address = null;
            }
        }
        return new PortConfig(fileName, port, address);
    }

    // ------------------------------------------------------------------
    // server.compression 热应用 / 其它 server.* 启动期配置提示
    // ------------------------------------------------------------------

    private static final String SERVER_COMPRESSION_PREFIX = "server.compression";
    private static final String COMPRESSION_ENABLED_KEY = "server.compression.enabled";
    private static final String COMPRESSION_MIN_SIZE_KEY = "server.compression.min-response-size";
    private static final String COMPRESSION_MIME_TYPES_KEY = "server.compression.mime-types";
    private static final String COMPRESSION_EXCLUDED_AGENTS_KEY = "server.compression.excluded-user-agents";
    private static final String BOOT_DEFAULT_COMPRESSION_MIME_TYPES =
            "text/html,text/xml,text/plain,text/css,text/javascript,application/javascript,application/json,application/xml";

    /**
     * 处理本次配置变更中的 {@code server.*} 键：
     * <ul>
     *     <li>{@code server.compression.*}：直接更新运行中 Tomcat Connector 的
     *     {@code AbstractHttp11Protocol} 压缩参数（与 Spring Boot 4 的
     *     {@code CompressionConnectorCustomizer} 一致），失败时提示需重启；</li>
     *     <li>其余 {@code server.*}（{@code server.tomcat.*} 线程池/连接器级参数、
     *     {@code server.servlet.context-path} 等启动期配置）：明确告警需重启，不静默失败。</li>
     * </ul>
     */
    static void applyServerConfig(ConfigurableApplicationContext context, Map<String, String> values,
                                  Set<String> changedKeys, Set<String> deletedKeys) {
        if (context == null) {
            return;
        }
        Set<String> tracked = new LinkedHashSet<>();
        if (changedKeys != null) {
            tracked.addAll(changedKeys);
        }
        if (deletedKeys != null) {
            tracked.addAll(deletedKeys);
        }
        if (tracked.isEmpty()) {
            return;
        }
        boolean compressionChanged = false;
        Set<String> tomcatChanged = new LinkedHashSet<>();
        Set<String> startupOnly = new LinkedHashSet<>();
        for (String key : tracked) {
            if (key == null || !key.startsWith("server.")) {
                continue;
            }
            if (SERVER_PORT_KEY.equals(key) || SERVER_ADDRESS_KEY.equals(key)) {
                continue; // 由端口热切换流程处理
            }
            if (key.equals(SERVER_COMPRESSION_PREFIX) || key.startsWith(SERVER_COMPRESSION_PREFIX + ".")) {
                compressionChanged = true;
                continue;
            }
            if (key.startsWith(SERVER_TOMCAT_PREFIX)) {
                boolean liveValueChange = changedKeys != null && changedKeys.contains(key)
                        && TOMCAT_PARAMS.containsKey(key);
                if (liveValueChange) {
                    tomcatChanged.add(key);
                } else {
                    startupOnly.add(key);
                }
                continue;
            }
            startupOnly.add(key);
        }
        if (compressionChanged) {
            applyCompression(context, values == null ? Map.of() : values);
        }
        if (!tomcatChanged.isEmpty()) {
            applyTomcatConfig(context, values == null ? Map.of() : values, tomcatChanged);
        }
        if (!startupOnly.isEmpty()) {
            HotReloadLog.warn("[spring] server.* configuration changed but is startup-only in Spring Boot "
                    + "and cannot be hot-applied, restart required: " + startupOnly);
        }
    }

    private static final String SERVER_TOMCAT_PREFIX = "server.tomcat";
    private static final String TOMCAT_THREADS_MAX_KEY = "server.tomcat.threads.max";
    private static final String TOMCAT_THREADS_MIN_SPARE_KEY = "server.tomcat.threads.min-spare";
    private static final String TOMCAT_MAX_CONNECTIONS_KEY = "server.tomcat.max-connections";
    private static final String TOMCAT_ACCEPT_COUNT_KEY = "server.tomcat.accept-count";
    private static final String TOMCAT_CONNECTION_TIMEOUT_KEY = "server.tomcat.connection-timeout";
    private static final String TOMCAT_KEEP_ALIVE_TIMEOUT_KEY = "server.tomcat.keep-alive-timeout";
    private static final String TOMCAT_MAX_KEEP_ALIVE_REQUESTS_KEY = "server.tomcat.max-keep-alive-requests";

    private record TomcatParam(String setter, String getter, int min, int max, boolean duration) { }

    private static final Map<String, TomcatParam> TOMCAT_PARAMS = Map.of(
            TOMCAT_THREADS_MAX_KEY, new TomcatParam("setMaxThreads", "getMaxThreads", 1, Integer.MAX_VALUE, false),
            TOMCAT_THREADS_MIN_SPARE_KEY, new TomcatParam("setMinSpareThreads", "getMinSpareThreads", 1, Integer.MAX_VALUE, false),
            TOMCAT_MAX_CONNECTIONS_KEY, new TomcatParam("setMaxConnections", "getMaxConnections", -1, Integer.MAX_VALUE, false),
            TOMCAT_ACCEPT_COUNT_KEY, new TomcatParam("setAcceptCount", "getAcceptCount", 1, Integer.MAX_VALUE, false),
            TOMCAT_CONNECTION_TIMEOUT_KEY, new TomcatParam("setConnectionTimeout", "getConnectionTimeout", 0, Integer.MAX_VALUE, true),
            TOMCAT_KEEP_ALIVE_TIMEOUT_KEY, new TomcatParam("setKeepAliveTimeout", "getKeepAliveTimeout", -1, Integer.MAX_VALUE, true),
            TOMCAT_MAX_KEEP_ALIVE_REQUESTS_KEY, new TomcatParam("setMaxKeepAliveRequests", "getMaxKeepAliveRequests", 1, Integer.MAX_VALUE, false)
    );

    /**
     * 热应用 Tomcat Connector / ProtocolHandler 级参数（线程池、连接数、accept 队列、超时、
     * keep-alive），逐一校验并在失败时回滚已应用的参数。
     */
    private static void applyTomcatConfig(ConfigurableApplicationContext context, Map<String, String> values,
                                          Set<String> keys) {
        Object webServer = readWebServer(context);
        if (webServer == null) {
            warnTomcatRestart(context, keys, "context is not a Spring Boot web context (no webServer)");
            return;
        }
        Object tomcat;
        try {
            tomcat = invokeNoArg(webServer, "getTomcat");
        } catch (Throwable t) {
            warnTomcatRestart(context, keys, "web server is not Tomcat: " + SpringConfigFileParser.unwrap(t));
            return;
        }
        if (tomcat == null) {
            warnTomcatRestart(context, keys, "web server returned null Tomcat");
            return;
        }
        Object connector = findConnector(tomcat);
        if (connector == null) {
            warnTomcatRestart(context, keys, "Tomcat Connector unavailable");
            return;
        }
        Object protocol;
        try {
            protocol = invokeNoArg(connector, "getProtocolHandler");
            if (protocol == null) {
                throw new IllegalStateException("Tomcat Connector protocol handler is null");
            }
        } catch (Throwable t) {
            warnTomcatRestart(context, keys, "cannot access Tomcat protocol handler: "
                    + SpringConfigFileParser.unwrap(t));
            return;
        }
        Map<String, Integer> newValues = new LinkedHashMap<>();
        try {
            for (String key : keys) {
                TomcatParam param = TOMCAT_PARAMS.get(key);
                String raw = values.get(key);
                if (param == null || raw == null || raw.isBlank()) {
                    continue;
                }
                long parsed;
                if (param.duration()) {
                    parsed = parseDurationMillis(raw, Long.MIN_VALUE);
                } else {
                    parsed = Long.parseLong(raw.trim());
                }
                if (parsed < param.min() || parsed > param.max()) {
                    throw new IllegalArgumentException(key + " out of range: " + raw);
                }
                newValues.put(key, (int) parsed);
            }
            Integer effectiveMax = newValues.get(TOMCAT_THREADS_MAX_KEY);
            if (effectiveMax == null) {
                effectiveMax = currentInt(protocol, TOMCAT_PARAMS.get(TOMCAT_THREADS_MAX_KEY).getter());
            }
            Integer newMinSpare = newValues.get(TOMCAT_THREADS_MIN_SPARE_KEY);
            if (newMinSpare != null && effectiveMax != null && newMinSpare > effectiveMax) {
                throw new IllegalArgumentException("server.tomcat.threads.min-spare (" + newMinSpare
                        + ") cannot exceed threads.max (" + effectiveMax + ")");
            }
        } catch (Throwable t) {
            warnTomcatRestart(context, keys, "invalid value: " + SpringConfigFileParser.unwrap(t));
            return;
        }
        if (newValues.isEmpty()) {
            return;
        }
        Map<String, Integer> oldValues = new LinkedHashMap<>();
        List<String> applied = new ArrayList<>();
        try {
            for (Map.Entry<String, Integer> entry : newValues.entrySet()) {
                TomcatParam param = TOMCAT_PARAMS.get(entry.getKey());
                Integer old = currentInt(protocol, param.getter());
                if (old != null) {
                    oldValues.put(entry.getKey(), old);
                }
                invokeWithInt(protocol, param.setter(), entry.getValue());
                applied.add(entry.getKey());
            }
            HotReloadLog.info("[spring] server.tomcat.* hot-applied to Tomcat protocol handler: " + newValues);
        } catch (Throwable t) {
            for (int i = applied.size() - 1; i >= 0; i--) {
                String key = applied.get(i);
                Integer old = oldValues.get(key);
                if (old == null) {
                    continue;
                }
                try {
                    invokeWithInt(protocol, TOMCAT_PARAMS.get(key).setter(), old);
                } catch (Throwable rollbackFailure) {
                    HotReloadLog.warn("[spring] failed to rollback " + key + " to " + old + ": "
                            + SpringConfigFileParser.unwrap(rollbackFailure));
                }
            }
            warnTomcatRestart(context, keys, "apply failed: " + SpringConfigFileParser.unwrap(t));
        }
    }

    private static Integer currentInt(Object target, String getter) {
        try {
            Object value = invokeNoArg(target, getter);
            if (value instanceof Number number) {
                return number.intValue();
            }
        } catch (Throwable ignored) {
            // getter unavailable
        }
        return null;
    }

    private static void warnTomcatRestart(ConfigurableApplicationContext context, Set<String> keys, String reason) {
        HotReloadLog.warn("[spring] server.tomcat.* configuration changed but cannot be hot-applied ("
                + reason + "), restart required: " + keys + "; context=" + safeName(context));
    }

    private static long parseDurationMillis(String raw, long defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String text = raw.trim().toLowerCase(Locale.ROOT);
        try {
            if (text.endsWith("ms")) {
                return Long.parseLong(text.substring(0, text.length() - 2).trim());
            }
            if (text.endsWith("s")) {
                return Math.multiplyExact(Long.parseLong(text.substring(0, text.length() - 1).trim()), 1000L);
            }
            if (text.endsWith("m")) {
                return Math.multiplyExact(Long.parseLong(text.substring(0, text.length() - 1).trim()), 60_000L);
            }
            if (text.endsWith("h")) {
                return Math.multiplyExact(Long.parseLong(text.substring(0, text.length() - 1).trim()), 3_600_000L);
            }
            if (text.endsWith("d")) {
                return Math.multiplyExact(Long.parseLong(text.substring(0, text.length() - 1).trim()), 86_400_000L);
            }
            return Long.parseLong(text);
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("invalid duration '" + raw + "'", e);
        }
    }

    private static void applyCompression(ConfigurableApplicationContext context, Map<String, String> values) {
        Object webServer = readWebServer(context);
        if (webServer == null) {
            warnCompressionRestart(context, "context is not a Spring Boot web context (no webServer)");
            return;
        }
        Object tomcat;
        try {
            tomcat = invokeNoArg(webServer, "getTomcat");
        } catch (Throwable t) {
            warnCompressionRestart(context, "web server is not Tomcat: "
                    + SpringConfigFileParser.unwrap(t));
            return;
        }
        if (tomcat == null) {
            warnCompressionRestart(context, "web server returned null Tomcat");
            return;
        }
        Object connector = findConnector(tomcat);
        if (connector == null) {
            warnCompressionRestart(context, "Tomcat Connector unavailable");
            return;
        }
        try {
            Object protocol = invokeNoArg(connector, "getProtocolHandler");
            if (protocol == null) {
                throw new IllegalStateException("Tomcat Connector protocol handler is null");
            }
            boolean enabled = parseBoolean(values.get(COMPRESSION_ENABLED_KEY), false);
            long minSizeBytes = SpringConfigFileParser.parseDataSizeBytes(
                    values.get(COMPRESSION_MIN_SIZE_KEY), 2048L);
            List<String> mimeTypes = listValues(values, COMPRESSION_MIME_TYPES_KEY);
            String mimeTypeValue = mimeTypes.isEmpty()
                    ? BOOT_DEFAULT_COMPRESSION_MIME_TYPES : String.join(",", mimeTypes);
            List<String> excludedAgents = listValues(values, COMPRESSION_EXCLUDED_AGENTS_KEY);
            invokeWithString(protocol, "setCompression", enabled ? "on" : "off");
            invokeWithInt(protocol, "setCompressionMinSize",
                    (int) Math.min(Integer.MAX_VALUE, Math.max(0L, minSizeBytes)));
            invokeWithString(protocol, "setCompressibleMimeType", mimeTypeValue);
            invokeWithString(protocol, "setNoCompressionUserAgents", String.join(",", excludedAgents));
            HotReloadLog.info("[spring] server.compression hot-applied to Tomcat protocol handler (enabled="
                    + enabled + ", min-response-size=" + minSizeBytes + "B, mime-types=" + mimeTypeValue + ")");
        } catch (Throwable t) {
            Throwable root = SpringConfigFileParser.unwrap(t);
            HotReloadLog.warn("[spring] failed to hot-apply server.compression to Tomcat connector, "
                    + "restart required: " + SpringConfigFileParser.formatFailure(t), root);
        }
    }

    private static void warnCompressionRestart(ConfigurableApplicationContext context, String reason) {
        HotReloadLog.warn("[spring] server.compression changed but cannot be hot-applied (" + reason
                + "), restart required; context=" + safeName(context));
    }

    private static boolean parseBoolean(String raw, boolean defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        String text = raw.trim();
        if ("true".equalsIgnoreCase(text) || "on".equalsIgnoreCase(text) || "yes".equalsIgnoreCase(text)) {
            return true;
        }
        if ("false".equalsIgnoreCase(text) || "off".equalsIgnoreCase(text) || "no".equalsIgnoreCase(text)) {
            return false;
        }
        return defaultValue;
    }

    /** 读取 YAML 标量（逗号分隔）或列表形式（key[0]、key[1]…）的配置值。 */
    private static List<String> listValues(Map<String, String> values, String key) {
        List<String> items = new ArrayList<>();
        if (values == null) {
            return items;
        }
        String scalar = values.get(key);
        if (scalar != null && !scalar.isBlank()) {
            for (String part : scalar.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    items.add(trimmed);
                }
            }
        }
        for (int i = 0; ; i++) {
            String indexed = values.get(key + "[" + i + "]");
            if (indexed == null) {
                break;
            }
            String trimmed = indexed.trim();
            if (!trimmed.isEmpty()) {
                items.add(trimmed);
            }
        }
        return items;
    }

    // ------------------------------------------------------------------
    // 上下文端口热切
    // ------------------------------------------------------------------

    private static void refreshContext(ConfigurableApplicationContext context, PortConfig config) {
        Object webServer = readWebServer(context);
        if (webServer == null) {
            HotReloadLog.debug("[spring] context is not a Spring Boot web context (no webServer), "
                    + "port hot switch skipped: " + safeName(context));
            return;
        }
        Object tomcat;
        try {
            tomcat = invokeNoArg(webServer, "getTomcat");
        } catch (NoSuchMethodException e) {
            HotReloadLog.debug("[spring] web server " + webServer.getClass().getName()
                    + " is not Tomcat, trying to rebuild web server");
            rebuildWebServer(context, webServer, config);
            return;
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[spring] cannot access Tomcat from web server "
                    + webServer.getClass().getName() + ": " + cause + "; trying to rebuild web server", cause);
            rebuildWebServer(context, webServer, config);
            return;
        }
        if (tomcat == null) {
            HotReloadLog.warn("[spring] web server returned null Tomcat, trying to rebuild web server");
            rebuildWebServer(context, webServer, config);
            return;
        }
        Object connector = findConnector(tomcat);
        if (connector == null) {
            HotReloadLog.warn("[spring] Tomcat has no Connector, trying to rebuild web server");
            rebuildWebServer(context, webServer, config);
            return;
        }
        int currentPort = getLocalPort(connector);
        if (currentPort == config.port) {
            HotReloadLog.debug("[spring] web server already listening on port " + config.port
                    + ", port hot switch skipped");
            ensureEnvironmentPort(context, config);
            return;
        }
        int configuredPort = getIntProperty(connector, "port", currentPort);
        int rollbackPort = configuredPort > 0 ? configuredPort : currentPort;

        boolean restarted = restartConnector(connector, rollbackPort, config.port, context);
        if (restarted) {
            ensureEnvironmentPort(context, config);
            HotReloadLog.info("[spring] web server port switched from " + currentPort + " to " + config.port
                    + " for context " + safeName(context));
        }
    }

    /**
     * 方案 B：重建 WebServer，适用于 Jetty / Undertow 等非 Tomcat 容器或 Tomcat Connector 方案不适用时。
     *
     * <p>顺序：判断当前端口 → 预先写入 Environment 新端口 → 反射创建新 WebServer →
     * {@code newServer.start()} → 停止旧 WebServer（异常忽略）→ 反射写回 {@code webServer} 字段 →
     * 尽力发布 {@code ServletWebServerInitializedEvent}。新 server 创建或启动失败时停掉它、
     * 回滚 Environment 并保留旧 server。</p>
     */
    private static void rebuildWebServer(ConfigurableApplicationContext context, Object oldWebServer,
                                         PortConfig config) {
        int currentPort = getWebServerPort(oldWebServer);
        if (currentPort == config.port) {
            HotReloadLog.debug("[spring] web server already listening on port " + config.port
                    + ", port hot switch skipped");
            ensureEnvironmentPort(context, config);
            return;
        }
        WebServerRebuilder rebuilder = WebServerRebuilder.prepare(context);
        if (!rebuilder.available()) {
            HotReloadLog.warn("[spring] web server " + oldWebServer.getClass().getName()
                    + " is not Tomcat and cannot be rebuilt, port hot switch not supported for context "
                    + safeName(context));
            return;
        }
        EnvironmentChange environmentChange = ensureEnvironmentPort(context, config);
        Object newWebServer;
        try {
            newWebServer = rebuilder.create(context, oldWebServer);
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[spring] failed to create new web server for port " + config.port
                    + " for context " + safeName(context) + ": " + cause + "; keeping old web server", cause);
            rollbackEnvironment(environmentChange);
            return;
        }
        if (newWebServer == null) {
            HotReloadLog.warn("[spring] rebuilt web server is null for port " + config.port
                    + " for context " + safeName(context) + "; keeping old web server");
            rollbackEnvironment(environmentChange);
            return;
        }
        try {
            // WebServerFactory.getWebServer(...) 返回的是已配置但未启动（暂停）的实例，需显式 start()。
            invokeNoArg(newWebServer, "start");
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[spring] failed to start rebuilt web server on port " + config.port
                    + " for context " + safeName(context) + ": " + cause + "; keeping old web server", cause);
            stopQuietly(newWebServer, "failed rebuilt web server");
            rollbackEnvironment(environmentChange);
            return;
        }
        stopQuietly(oldWebServer, "old web server");
        if (!writeWebServerField(context, newWebServer)) {
            HotReloadLog.warn("[spring] new web server started on port " + config.port
                    + " but cannot replace webServer field for context " + safeName(context));
            stopQuietly(newWebServer, "rebuilt web server");
            return;
        }
        publishWebServerInitializedEvent(context, newWebServer);
        HotReloadLog.info("[spring] web server rebuilt and port switched from " + currentPort + " to "
                + config.port + " for context " + safeName(context));
    }

    private static int getWebServerPort(Object webServer) {
        try {
            Object value = invokeNoArg(webServer, "getPort");
            if (value instanceof Number number) {
                return number.intValue();
            }
        } catch (Throwable ignored) {
            // 无法读取端口时按未知处理，继续尝试重建
        }
        return -1;
    }

    private static boolean writeWebServerField(ConfigurableApplicationContext context, Object newWebServer) {
        try {
            Field field = findWebServerField(context.getClass());
            if (field == null) {
                return false;
            }
            field.setAccessible(true);
            field.set(context, newWebServer);
            return true;
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[spring] cannot replace webServer field on " + safeName(context)
                    + ": " + cause, cause);
            return false;
        }
    }

    private static void stopQuietly(Object webServer, String description) {
        if (webServer == null) {
            return;
        }
        try {
            invokeNoArg(webServer, "stop");
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] ignoring failure to stop " + description + " "
                    + webServer.getClass().getName() + ": " + unwrap(t));
        }
    }

    /**
     * 尽力发布 {@code ServletWebServerInitializedEvent}（Boot 3/4 的类包名不同，按类名逐个尝试，
     * 构造参数按实际类型匹配）；任何失败仅 debug，不影响端口切换结果。
     */
    private static void publishWebServerInitializedEvent(ConfigurableApplicationContext context,
                                                         Object newWebServer) {
        try {
            Object event = createWebServerInitializedEvent(context, newWebServer);
            if (event == null) {
                return;
            }
            Method publish = findPublishEventMethod(context.getClass(), event.getClass());
            if (publish == null) {
                HotReloadLog.debug("[spring] no publishEvent(Object) method on context "
                        + safeName(context) + ", web server initialized event not published");
                return;
            }
            invoke(context, publish, event);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot publish web server initialized event for context "
                    + safeName(context) + ": " + unwrap(t));
        }
    }

    private static Object createWebServerInitializedEvent(ConfigurableApplicationContext context,
                                                          Object webServer) {
        ClassLoader loader = context.getClass().getClassLoader();
        if (loader == null) {
            loader = Thread.currentThread().getContextClassLoader();
        }
        for (String className : WEB_SERVER_INITIALIZED_EVENT_CLASSES) {
            try {
                Class<?> eventClass = Class.forName(className, false, loader);
                for (Constructor<?> constructor : eventClass.getConstructors()) {
                    Class<?>[] parameterTypes = constructor.getParameterTypes();
                    if (parameterTypes.length == 2
                            && parameterTypes[0].isInstance(webServer)
                            && parameterTypes[1].isInstance(context)) {
                        return constructor.newInstance(webServer, context);
                    }
                }
            } catch (Throwable ignored) {
                // 尝试下一个 Boot 版本的类名
            }
        }
        return null;
    }

    private static Method findPublishEventMethod(Class<?> type, Class<?> eventType) {
        for (Method method : type.getMethods()) {
            if ("publishEvent".equals(method.getName())
                    && method.getParameterCount() == 1
                    && method.getParameterTypes()[0].isAssignableFrom(eventType)) {
                return method;
            }
        }
        return null;
    }

    private static void rollbackEnvironment(EnvironmentChange change) {
        if (change != null) {
            change.rollback();
        }
    }

    /**
     * 反射读取 ServletWebServerApplicationContext 的 {@code webServer} 字段。
     * Boot 3.x 与 4.x 的类包名不同，但字段名与类型一致，因此沿类层级按字段名 + 类型名查找。
     */
    private static Object readWebServer(ConfigurableApplicationContext context) {
        try {
            Field field = findWebServerField(context.getClass());
            if (field == null) {
                return null;
            }
            field.setAccessible(true);
            return field.get(context);
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.debug("[spring] cannot read webServer field from " + safeName(context)
                    + ": " + cause);
            return null;
        }
    }

    private static Field findWebServerField(Class<?> contextType) {
        for (Class<?> current = contextType; current != null && current != Object.class;
             current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(WEB_SERVER_FIELD);
                String typeName = field.getType().getSimpleName();
                if (typeName.equals("WebServer") || typeName.endsWith("WebServer")) {
                    return field;
                }
            } catch (NoSuchFieldException ignored) {
                // continue up the hierarchy
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static Object findConnector(Object tomcat) {
        try {
            Object service = invokeNoArg(tomcat, "getService");
            if (service != null) {
                Object connectors = invokeNoArg(service, "findConnectors");
                if (connectors instanceof Object[] array && array.length > 0) {
                    return array[0];
                }
            }
        } catch (Throwable ignored) {
            // fall back to getConnector()
        }
        try {
            return invokeNoArg(tomcat, "getConnector");
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[spring] cannot obtain Tomcat Connector: " + cause, cause);
            return null;
        }
    }

    /**
     * 停止旧 Connector → 修改端口 → 重新启动；失败时尝试回滚到旧端口。
     */
    private static boolean restartConnector(Object connector, int rollbackPort, int newPort,
                                            ConfigurableApplicationContext context) {
        try {
            invokeNoArg(connector, "stop");
            invokeWithInt(connector, "setPort", newPort);
            invokeNoArg(connector, "start");
            int boundPort = getLocalPort(connector);
            if (boundPort != newPort) {
                throw new IllegalStateException("connector started on port " + boundPort
                        + " instead of expected " + newPort);
            }
            return true;
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[spring] failed to switch web server port to " + newPort
                    + " for context " + safeName(context) + ": " + cause + "; trying rollback to "
                    + rollbackPort, cause);
            rollbackConnector(connector, rollbackPort, context);
            return false;
        }
    }

    private static void rollbackConnector(Object connector, int rollbackPort,
                                          ConfigurableApplicationContext context) {
        try {
            invokeNoArg(connector, "stop");
            invokeWithInt(connector, "setPort", rollbackPort);
            invokeNoArg(connector, "start");
            int boundPort = getLocalPort(connector);
            HotReloadLog.warn("[spring] web server port rolled back to " + rollbackPort
                    + " (bound " + boundPort + ") for context " + safeName(context));
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[spring] web server port rollback to " + rollbackPort + " failed for context "
                    + safeName(context) + ": " + cause, cause);
        }
    }

    private static int getLocalPort(Object connector) {
        try {
            Object value = invokeNoArg(connector, "getLocalPort");
            if (value instanceof Number number) {
                return number.intValue();
            }
        } catch (Throwable ignored) {
            // fall back to configured port
        }
        return getIntProperty(connector, "getPort", -1);
    }

    private static int getIntProperty(Object target, String methodName, int fallback) {
        try {
            Object value = invokeNoArg(target, methodName);
            if (value instanceof Number number) {
                return number.intValue();
            }
        } catch (Throwable ignored) {
            // fall back
        }
        return fallback;
    }

    /**
     * 把新的 {@code server.port} 写入上下文 Environment 的最高优先级属性源。
     * 若 Environment 已经解析出新值（例如 SpringConfigRefresher 已写入），则不重复添加。
     *
     * @return 本次实际修改 Environment 时返回回滚句柄（供方案 B 重建失败时恢复），否则返回 null
     */
    private static EnvironmentChange ensureEnvironmentPort(ConfigurableApplicationContext context,
                                                           PortConfig config) {
        try {
            Environment environment = context.getEnvironment();
            String currentPort = environment.getProperty(SERVER_PORT_KEY);
            boolean portMatches = currentPort != null && currentPort.trim().equals(String.valueOf(config.port));
            boolean addressMatches = config.address == null
                    || config.address.equals(environment.getProperty(SERVER_ADDRESS_KEY));
            if (portMatches && addressMatches) {
                return null;
            }
            if (!(environment instanceof ConfigurableEnvironment configurableEnvironment)) {
                return null;
            }
            MutablePropertySources sources = configurableEnvironment.getPropertySources();
            String sourceName = ENV_SOURCE_PREFIX + config.fileName;
            PropertySource<?> previousSource = sources.contains(sourceName) ? sources.get(sourceName) : null;
            if (sources.contains(sourceName)) {
                sources.remove(sourceName);
            }
            Map<String, Object> values = new LinkedHashMap<>();
            values.put(SERVER_PORT_KEY, String.valueOf(config.port));
            if (config.address != null) {
                values.put(SERVER_ADDRESS_KEY, config.address);
            }
            sources.addFirst(new MapPropertySource(sourceName, values));
            return new EnvironmentChange(sources, sourceName, previousSource);
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.debug("[spring] cannot write server.port to environment: " + cause);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 反射辅助
    // ------------------------------------------------------------------

    private static Object invokeNoArg(Object target, String methodName) throws Exception {
        if (target == null) {
            throw new IllegalArgumentException("cannot invoke " + methodName + "() on null target");
        }
        Method method = findMethod(target.getClass(), methodName, new Class<?>[0]);
        if (method == null) {
            throw new NoSuchMethodException(target.getClass().getName() + "#" + methodName + "()");
        }
        return invoke(target, method);
    }

    private static Object invokeWithInt(Object target, String methodName, int value) throws Exception {
        if (target == null) {
            throw new IllegalArgumentException("cannot invoke " + methodName + "(int) on null target");
        }
        Method method = findMethod(target.getClass(), methodName, new Class<?>[]{int.class});
        if (method == null) {
            throw new NoSuchMethodException(target.getClass().getName() + "#" + methodName + "(int)");
        }
        return invoke(target, method, value);
    }

    private static Object invokeWithString(Object target, String methodName, String value) throws Exception {
        if (target == null) {
            throw new IllegalArgumentException("cannot invoke " + methodName + "(String) on null target");
        }
        Method method = findMethod(target.getClass(), methodName, new Class<?>[]{String.class});
        if (method == null) {
            throw new NoSuchMethodException(target.getClass().getName() + "#" + methodName + "(String)");
        }
        return invoke(target, method, value);
    }

    private static Object invoke(Object target, Method method, Object... args) throws Exception {
        try {
            method.setAccessible(true);
        } catch (Throwable ignored) {
            // public method may still be invokable
        }
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw e;
        }
    }

    private static Method findMethod(Class<?> type, String name, Class<?>[] parameterTypes) {
        if (type == null) {
            return null;
        }
        try {
            return type.getMethod(name, parameterTypes);
        } catch (Throwable ignored) {
            // fall through to declared methods
        }
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                return current.getDeclaredMethod(name, parameterTypes);
            } catch (NoSuchMethodException ignored) {
                // continue up the hierarchy
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static String safeName(ConfigurableApplicationContext context) {
        try {
            Object displayName = context.getDisplayName();
            if (displayName != null) {
                return String.valueOf(displayName);
            }
        } catch (Throwable ignored) {
            // 退回到类名
        }
        return context.getClass().getName();
    }

    private static Throwable unwrap(Throwable t) {
        Throwable current = t;
        while (current instanceof InvocationTargetException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /**
     * Environment 写入操作的回滚句柄：恢复先前的 {@code hotreload:web-server:<file>} 属性源。
     */
    private static final class EnvironmentChange {
        private final MutablePropertySources sources;
        private final String sourceName;
        private final PropertySource<?> previousSource;

        EnvironmentChange(MutablePropertySources sources, String sourceName, PropertySource<?> previousSource) {
            this.sources = sources;
            this.sourceName = sourceName;
            this.previousSource = previousSource;
        }

        void rollback() {
            try {
                if (sources.contains(sourceName)) {
                    sources.remove(sourceName);
                }
                if (previousSource != null) {
                    sources.addFirst(previousSource);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot rollback server.port in environment: " + unwrap(t));
            }
        }
    }

    /**
     * 反射重建 WebServer 的策略封装。
     *
     * <p>优先使用上下文上返回 WebServer 的 {@code createWebServer()}（便于测试桩或自定义上下文）；
     * Spring Boot 2/3/4 实际的 {@code createWebServer()} 是 {@code private void}，且只在
     * {@code webServer == null && servletContext == null} 时创建，因此真实 Boot 上下文走
     * {@code getWebServerFactory()} + {@code getWebServer(ServletContextInitializer...)}，
     * 初始器通过上下文的 {@code getSelfInitializer()} 获取（它会在新 ServletContext 上回放
     * 所有 ServletContextInitializer Bean，不能重复单独传入，否则会重复注册）。</p>
     */
    private static final class WebServerRebuilder {
        private final Method createWebServerMethod;
        private final Object factory;
        private final Method getWebServerMethod;
        private final Method selfInitializerMethod;

        private WebServerRebuilder(Method createWebServerMethod, Object factory, Method getWebServerMethod,
                                   Method selfInitializerMethod) {
            this.createWebServerMethod = createWebServerMethod;
            this.factory = factory;
            this.getWebServerMethod = getWebServerMethod;
            this.selfInitializerMethod = selfInitializerMethod;
        }

        static WebServerRebuilder prepare(ConfigurableApplicationContext context) {
            Method createMethod = findDirectCreateWebServerMethod(context.getClass());
            Object factory = null;
            Method getWebServerMethod = null;
            try {
                Method factoryMethod = findMethod(context.getClass(), GET_WEB_SERVER_FACTORY_METHOD,
                        new Class<?>[0]);
                if (factoryMethod != null) {
                    Object candidate = invoke(context, factoryMethod);
                    if (candidate != null) {
                        Method webServerMethod = findGetWebServerMethod(candidate.getClass());
                        if (webServerMethod != null) {
                            factory = candidate;
                            getWebServerMethod = webServerMethod;
                        }
                    }
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot resolve ServletWebServerFactory for rebuild: "
                        + unwrap(t));
            }
            Method selfInitializerMethod = findMethod(context.getClass(), GET_SELF_INITIALIZER_METHOD,
                    new Class<?>[0]);
            return new WebServerRebuilder(createMethod, factory, getWebServerMethod, selfInitializerMethod);
        }

        boolean available() {
            return createWebServerMethod != null || (factory != null && getWebServerMethod != null);
        }

        Object create(ConfigurableApplicationContext context, Object oldWebServer) throws Exception {
            if (createWebServerMethod != null) {
                try {
                    Object created = invoke(context, createWebServerMethod);
                    if (created != null) {
                        return created;
                    }
                    Object fieldValue = readWebServer(context);
                    if (fieldValue != null && fieldValue != oldWebServer) {
                        return fieldValue;
                    }
                    HotReloadLog.debug("[spring] createWebServer() returned null, trying ServletWebServerFactory");
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] createWebServer() failed: " + unwrap(t)
                            + ", trying ServletWebServerFactory");
                }
            }
            if (factory == null || getWebServerMethod == null) {
                throw new IllegalStateException("no usable createWebServer() or getWebServerFactory() on "
                        + context.getClass().getName());
            }
            Object[] arguments = buildInitializerArguments(context);
            Object created = invoke(factory, getWebServerMethod, arguments);
            if (created == null) {
                throw new IllegalStateException("web server factory returned null WebServer");
            }
            return created;
        }

        private Object[] buildInitializerArguments(ConfigurableApplicationContext context) {
            Class<?> parameterType = getWebServerMethod.getParameterTypes()[0];
            Class<?> componentType = parameterType.getComponentType();
            List<Object> initializers = new ArrayList<>();
            if (selfInitializerMethod != null) {
                try {
                    Object selfInitializer = invoke(context, selfInitializerMethod);
                    if (selfInitializer != null && componentType != null
                            && componentType.isInstance(selfInitializer)) {
                        initializers.add(selfInitializer);
                    }
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] cannot obtain context self initializer: " + unwrap(t));
                }
            }
            Object array = Array.newInstance(componentType, initializers.size());
            for (int i = 0; i < initializers.size(); i++) {
                Array.set(array, i, initializers.get(i));
            }
            return new Object[]{array};
        }
    }

    private static Method findDirectCreateWebServerMethod(Class<?> contextType) {
        Method method = findMethod(contextType, CREATE_WEB_SERVER_METHOD, new Class<?>[0]);
        if (method == null) {
            return null;
        }
        Class<?> returnType = method.getReturnType();
        if (returnType == void.class || returnType == Void.class) {
            // Boot 2/3/4 的 ServletWebServerApplicationContext.createWebServer() 为 private void，
            // 且只在 webServer == null && servletContext == null 时创建新实例；运行中不满足该前提，
            // 再次调用不会产生新 WebServer，因此交由 ServletWebServerFactory 路径重建。
            HotReloadLog.debug("[spring] context createWebServer() returns void, "
                    + "rebuilding WebServer via ServletWebServerFactory");
            return null;
        }
        return method;
    }

    private static Method findGetWebServerMethod(Class<?> factoryType) {
        for (Method method : factoryType.getMethods()) {
            if (GET_WEB_SERVER_METHOD.equals(method.getName())
                    && method.getParameterCount() == 1
                    && method.getParameterTypes()[0].isArray()) {
                return method;
            }
        }
        for (Class<?> current = factoryType; current != null && current != Object.class;
             current = current.getSuperclass()) {
            try {
                for (Method method : current.getDeclaredMethods()) {
                    if (GET_WEB_SERVER_METHOD.equals(method.getName())
                            && method.getParameterCount() == 1
                            && method.getParameterTypes()[0].isArray()) {
                        return method;
                    }
                }
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /** 解析后的配置文件：文件名 + YAML 多文档扁平结果（按文档顺序）。 */
    private static final class ParsedConfig {
        final String fileName;
        final List<Map<String, String>> documents;

        ParsedConfig(String fileName, List<Map<String, String>> documents) {
            this.fileName = fileName;
            this.documents = documents;
        }
    }

    /**
     * 解析出的端口配置：文件名、目标端口与可选的 server.address。
     */
    static final class PortConfig {
        final String fileName;
        final int port;
        final String address;

        PortConfig(String fileName, int port, String address) {
            this.fileName = fileName;
            this.port = port;
            this.address = address;
        }
    }
}
