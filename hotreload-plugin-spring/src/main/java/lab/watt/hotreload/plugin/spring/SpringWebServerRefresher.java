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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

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
        List<PortConfig> configs = new ArrayList<>();
        for (Path path : paths) {
            try {
                PortConfig config = parsePortConfig(path);
                if (config != null) {
                    configs.add(config);
                }
            } catch (Throwable t) {
                Throwable cause = unwrap(t);
                HotReloadLog.warn("[spring] cannot parse server.port from " + path + ": " + cause, cause);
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
        for (PortConfig config : configs) {
            for (ConfigurableApplicationContext context : contexts) {
                try {
                    refreshContext(context, config);
                } catch (Throwable t) {
                    Throwable cause = unwrap(t);
                    HotReloadLog.warn("[spring] web server port refresh failed for context "
                            + safeName(context) + ": " + cause, cause);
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
        Map<String, String> values = loadValues(path, lowerName);
        if (values == null) {
            return null;
        }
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

    private static Map<String, String> loadValues(Path path, String lowerName) {
        try {
            if (lowerName.endsWith(".properties")) {
                Properties properties = new Properties();
                try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                    properties.load(reader);
                }
                Map<String, String> values = new LinkedHashMap<>();
                for (String name : properties.stringPropertyNames()) {
                    values.put(name, properties.getProperty(name));
                }
                return values;
            }
            try (InputStream in = Files.newInputStream(path);
                 Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                Object loaded = loadYaml(reader);
                Map<String, String> values = new LinkedHashMap<>();
                flatten("", loaded, values);
                return values;
            }
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] cannot parse config file " + path + ": " + t);
            return null;
        }
    }

    private static Object loadYaml(Reader reader) throws Exception {
        Class<?> yamlClass = Class.forName("org.yaml.snakeyaml.Yaml");
        Object yaml = yamlClass.getConstructor().newInstance();
        for (Method method : yamlClass.getMethods()) {
            if ("load".equals(method.getName())
                    && method.getParameterCount() == 1
                    && method.getParameterTypes()[0].isAssignableFrom(Reader.class)) {
                return method.invoke(yaml, reader);
            }
        }
        throw new IllegalStateException("snakeyaml Yaml.load(Reader) not found");
    }

    private static void flatten(String prefix, Object value, Map<String, String> out) {
        if (value == null) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = entry.getKey() == null ? "" : String.valueOf(entry.getKey());
                String next = prefix.isEmpty() ? key : prefix + "." + key;
                flatten(next, entry.getValue(), out);
            }
        } else if (value instanceof Collection<?> collection) {
            int index = 0;
            for (Object item : collection) {
                flatten(prefix + "[" + index + "]", item, out);
                index++;
            }
        } else {
            out.put(prefix, String.valueOf(value));
        }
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
