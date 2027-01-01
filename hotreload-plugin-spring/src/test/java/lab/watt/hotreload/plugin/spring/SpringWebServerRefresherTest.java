package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.boot.web.server.servlet.ServletWebServerFactory;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SpringWebServerRefresher} 测试：配置解析与端口判定、真实嵌入式 Tomcat 端到端端口热切、
 * 端口被占用回滚、异常隔离。
 */
class SpringWebServerRefresherTest {

    private final List<ConfigurableApplicationContext> opened = new ArrayList<>();

    @AfterEach
    void closeOpenedContexts() {
        for (ConfigurableApplicationContext context : opened) {
            try {
                context.close();
            } catch (Throwable ignored) {
                // ignore
            }
        }
        opened.clear();
    }

    @Test
    void ignoresEmptyPathsAndNonConfigResources(@TempDir Path directory) throws Exception {
        assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(null));
        assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of()));

        Path textFile = directory.resolve("notes.txt");
        Files.writeString(textFile, "server.port=18080\n");
        assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of(textFile)));

        Path missingConfig = directory.resolve("missing.properties");
        assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of(missingConfig)));
        assertNull(SpringWebServerRefresher.parsePortConfig(textFile));
        assertNull(SpringWebServerRefresher.parsePortConfig(missingConfig));
    }

    @Test
    void skipsConfigWithoutPortOrWithInvalidPort(@TempDir Path directory) throws Exception {
        ServletWebServerApplicationContext context = startWebContext();
        int oldPort = context.getWebServer().getPort();
        assertPortResponds(oldPort);

        Path properties = directory.resolve("application.properties");
        for (String content : List.of(
                "demo.value=hello\n",
                "server.port=abc\n",
                "server.port=0\n",
                "server.port=-1\n",
                "server.port=65536\n")) {
            Files.writeString(properties, content);
            assertNull(SpringWebServerRefresher.parsePortConfig(properties), content);
            assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of(properties)));
            assertPortResponds(oldPort);
        }

        Path yaml = directory.resolve("application.yml");
        Files.writeString(yaml, "server:\n  port: not-a-number\n");
        assertNull(SpringWebServerRefresher.parsePortConfig(yaml));
        assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of(yaml)));
        assertPortResponds(oldPort);
        assertEquals(oldPort, context.getWebServer().getPort());
    }

    @Test
    void skipsNonWebAndNonBootContexts(@TempDir Path directory) throws Exception {
        try (AnnotationConfigApplicationContext plain = new AnnotationConfigApplicationContext()) {
            plain.refresh();
            SpringContextRegistry.registerContext(plain);

            Path properties = directory.resolve("application.properties");
            Files.writeString(properties, "server.port=" + freePort() + "\n");
            assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of(properties)));
            assertFalse(hasHotReloadWebServerSource(plain.getEnvironment()), "非 Web 上下文不应写入 hotreload:web-server 属性源");
        }

        try (StubWebContext nonTomcat = new StubWebContext(new NonTomcatWebServer())) {
            nonTomcat.refresh();
            SpringContextRegistry.registerContext(nonTomcat);

            Path properties = directory.resolve("application.properties");
            Files.writeString(properties, "server.port=" + freePort() + "\n");
            assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of(properties)));
            assertFalse(hasHotReloadWebServerSource(nonTomcat.getEnvironment()), "非 Tomcat 上下文不应写入 hotreload:web-server 属性源");
        }
    }

    @Test
    void noActiveContextIsSafe(@TempDir Path directory) throws Exception {
        Path properties = directory.resolve("application.properties");
        Files.writeString(properties, "server.port=" + freePort() + "\n");
        assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of(properties)));
    }

    @Test
    void switchesRealEmbeddedTomcatToNewPort(@TempDir Path directory) throws Exception {
        ServletWebServerApplicationContext context = startWebContext();
        int oldPort = context.getWebServer().getPort();
        assertPortResponds(oldPort);

        int newPort = freePort();
        Path properties = directory.resolve("application.properties");
        Files.writeString(properties, "server.port=" + newPort + "\n");
        SpringWebServerRefresher.refresh(List.of(properties));

        assertEquals(newPort, context.getWebServer().getPort());
        assertEquals(String.valueOf(newPort), context.getEnvironment().getProperty("server.port"));
        assertPortResponds(newPort);
        awaitNoListener(oldPort);
    }

    @Test
    void switchesViaYamlConfig(@TempDir Path directory) throws Exception {
        ServletWebServerApplicationContext context = startWebContext();
        int oldPort = context.getWebServer().getPort();
        int newPort = freePort();
        Path yaml = directory.resolve("application.yml");
        Files.writeString(yaml, "server:\n  port: " + newPort + "\n");

        SpringWebServerRefresher.refresh(List.of(yaml));

        assertEquals(newPort, context.getWebServer().getPort());
        assertEquals(String.valueOf(newPort), context.getEnvironment().getProperty("server.port"));
        assertPortResponds(newPort);
        awaitNoListener(oldPort);

        Path yamlOther = directory.resolve("settings.yaml");
        Files.writeString(yamlOther, "server:\n  port: 18080\n");
        SpringWebServerRefresher.PortConfig parsed = SpringWebServerRefresher.parsePortConfig(yamlOther);
        assertNotNull(parsed);
        assertEquals(18080, parsed.port);
    }

    @Test
    void rollsBackWhenNewPortIsOccupied(@TempDir Path directory) throws Exception {
        ServletWebServerApplicationContext context = startWebContext();
        int oldPort = context.getWebServer().getPort();
        assertPortResponds(oldPort);

        try (ServerSocket blocker = new ServerSocket()) {
            blocker.setReuseAddress(false);
            blocker.bind(new InetSocketAddress("0.0.0.0", 0));
            int busyPort = blocker.getLocalPort();
            Path properties = directory.resolve("application.properties");
            Files.writeString(properties, "server.port=" + busyPort + "\n");

            assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of(properties)));

            assertEquals(oldPort, context.getWebServer().getPort());
            assertPortResponds(oldPort);
            assertTrue(canConnect(busyPort), "occupied port should still belong to the blocker");
        }
    }

    @Test
    void isolatesFailureInOneContextAndStillSwitchesAnother(@TempDir Path directory) throws Exception {
        try (StubWebContext broken = new StubWebContext(new ThrowingTomcatWebServer())) {
            broken.refresh();
            SpringContextRegistry.registerContext(broken);

            ServletWebServerApplicationContext working = startWebContext();
            int oldPort = working.getWebServer().getPort();
            int newPort = freePort();
            Path properties = directory.resolve("application.properties");
            Files.writeString(properties, "server.port=" + newPort + "\n");

            assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of(properties)));

            assertEquals(newPort, working.getWebServer().getPort());
            assertPortResponds(newPort);
            awaitNoListener(oldPort);
        }
    }

    @Test
    void rebuildsNonTomcatWebServerViaCreateWebServer(@TempDir Path directory) throws Exception {
        FakeWebServer oldServer = new FakeWebServer(18081);
        try (RebuildableWebContext context = new RebuildableWebContext(oldServer)) {
            context.refresh();
            SpringContextRegistry.registerContext(context);

            int newPort = freePort();
            Path properties = directory.resolve("application.properties");
            Files.writeString(properties, "server.port=" + newPort + "\n");

            assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of(properties)));

            assertEquals(1, context.createdServers().size());
            FakeWebServer newServer = context.createdServers().get(0);
            assertTrue(newServer.started);
            assertEquals(newPort, newServer.getPort());
            assertTrue(oldServer.stopped);
            assertSame(newServer, context.currentWebServer());
            assertEquals(String.valueOf(newPort), context.getEnvironment().getProperty("server.port"));
        }
    }

    @Test
    void skipsRebuildWhenNonTomcatAlreadyOnTargetPort(@TempDir Path directory) throws Exception {
        int port = freePort();
        FakeWebServer oldServer = new FakeWebServer(port);
        try (RebuildableWebContext context = new RebuildableWebContext(oldServer)) {
            context.refresh();
            SpringContextRegistry.registerContext(context);

            Path properties = directory.resolve("application.properties");
            Files.writeString(properties, "server.port=" + port + "\n");

            assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of(properties)));

            assertTrue(context.createdServers().isEmpty());
            assertFalse(oldServer.stopped);
            assertSame(oldServer, context.currentWebServer());
            assertEquals(String.valueOf(port), context.getEnvironment().getProperty("server.port"));
        }
    }

    @Test
    void keepsOldNonTomcatServerWhenRebuildStartFails(@TempDir Path directory) throws Exception {
        FakeWebServer oldServer = new FakeWebServer(18082);
        try (RebuildableWebContext context = new RebuildableWebContext(oldServer)) {
            context.failNewServerStart(true);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            int newPort = freePort();
            Path properties = directory.resolve("application.properties");
            Files.writeString(properties, "server.port=" + newPort + "\n");

            String stderr = captureStderr(() -> assertDoesNotThrow(
                    () -> SpringWebServerRefresher.refresh(List.of(properties))));

            assertEquals(1, context.createdServers().size());
            FakeWebServer newServer = context.createdServers().get(0);
            assertTrue(newServer.stopped);
            assertFalse(oldServer.stopped);
            assertSame(oldServer, context.currentWebServer());
            assertFalse(hasHotReloadWebServerSource(context.getEnvironment()), "重建失败不应写入 hotreload:web-server 属性源");
            assertTrue(stderr.contains("keeping old web server"), stderr);
        }
    }

    @Test
    void skipsNonTomcatServerWhenRebuildIsNotSupported(@TempDir Path directory) throws Exception {
        NonTomcatWebServer oldServer = new NonTomcatWebServer();
        try (StubWebContext context = new StubWebContext(oldServer)) {
            context.refresh();
            SpringContextRegistry.registerContext(context);

            int newPort = freePort();
            Path properties = directory.resolve("application.properties");
            Files.writeString(properties, "server.port=" + newPort + "\n");

            String stderr = captureStderr(() -> assertDoesNotThrow(
                    () -> SpringWebServerRefresher.refresh(List.of(properties))));

            assertFalse(hasHotReloadWebServerSource(context.getEnvironment()), "不可重建的 WebServer 不应写入 hotreload:web-server 属性源");
            assertSame(oldServer, context.currentWebServer());
            assertTrue(stderr.contains("cannot be rebuilt"), stderr);
        }
    }

    @Test
    void hotAppliesServerCompressionToRunningTomcatConnector(@TempDir Path directory) throws Exception {
        ServletWebServerApplicationContext context = startWebContext();
        Object webServer = context.getWebServer();
        Object tomcat = invokeNoArg(webServer, "getTomcat");
        Object service = invokeNoArg(tomcat, "getService");
        Object[] connectors = (Object[]) invokeNoArg(service, "findConnectors");
        Object connector = connectors[0];
        Object protocol = invokeNoArg(connector, "getProtocolHandler");

        Path yml = directory.resolve("application.yml");
        Files.writeString(yml, "server:\n  compression:\n    enabled: true\n"
                + "    min-response-size: 1KB\n    mime-types: text/html, application/json\n");
        assertDoesNotThrow(() -> SpringConfigRefresher.refresh(List.of(yml)));
        assertEquals("on", invokeNoArg(protocol, "getCompression"));
        assertEquals(1024, invokeNoArg(protocol, "getCompressionMinSize"));
        assertEquals("text/html,application/json", invokeNoArg(protocol, "getCompressibleMimeType"));

        // 关闭压缩并移除 mime-types：应恢复关闭与 Boot 默认列表
        Files.writeString(yml, "server:\n  compression:\n    enabled: false\n");
        assertDoesNotThrow(() -> SpringConfigRefresher.refresh(List.of(yml)));
        assertEquals("off", invokeNoArg(protocol, "getCompression"));
        assertEquals("text/html,text/xml,text/plain,text/css,text/javascript,"
                        + "application/javascript,application/json,application/xml",
                invokeNoArg(protocol, "getCompressibleMimeType"));
    }

    @Test
    void hotAppliesServerTomcatConnectorParameters(@TempDir Path directory) throws Exception {
        ServletWebServerApplicationContext context = startWebContext();
        Object tomcat = invokeNoArg(context.getWebServer(), "getTomcat");
        Object service = invokeNoArg(tomcat, "getService");
        Object[] connectors = (Object[]) invokeNoArg(service, "findConnectors");
        Object protocol = invokeNoArg(connectors[0], "getProtocolHandler");

        Path yml = directory.resolve("application.yml");
        Files.writeString(yml, "server:\n  tomcat:\n    threads:\n      max: 123\n      min-spare: 12\n"
                + "    max-connections: 321\n    accept-count: 42\n"
                + "    connection-timeout: 1500ms\n    keep-alive-timeout: 3s\n"
                + "    max-keep-alive-requests: 77\n");
        assertDoesNotThrow(() -> SpringConfigRefresher.refresh(List.of(yml)));
        assertEquals(123, invokeNoArg(protocol, "getMaxThreads"));
        assertEquals(12, invokeNoArg(protocol, "getMinSpareThreads"));
        assertEquals(321, invokeNoArg(protocol, "getMaxConnections"));
        assertEquals(42, invokeNoArg(protocol, "getAcceptCount"));
        assertEquals(1500, invokeNoArg(protocol, "getConnectionTimeout"));
        assertEquals(3000, invokeNoArg(protocol, "getKeepAliveTimeout"));
        assertEquals(77, invokeNoArg(protocol, "getMaxKeepAliveRequests"));

        // 非法组合（min-spare > max）整体拒绝并告警，不改动已生效值
        Files.writeString(yml, "server:\n  tomcat:\n    threads:\n      max: 100\n      min-spare: 200\n");
        String stderr = captureStderr(() -> assertDoesNotThrow(
                () -> SpringConfigRefresher.refresh(List.of(yml))));
        assertTrue(stderr.contains("restart required"), stderr);
        assertEquals(123, invokeNoArg(protocol, "getMaxThreads"));
        assertEquals(12, invokeNoArg(protocol, "getMinSpareThreads"));
    }

    private static Object invokeNoArg(Object target, String methodName) throws Exception {
        java.lang.reflect.Method method = null;
        for (Class<?> type = target.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            try {
                method = type.getDeclaredMethod(methodName);
                break;
            } catch (NoSuchMethodException ignored) {
                // continue up hierarchy
            }
        }
        if (method == null) {
            throw new NoSuchMethodException(target.getClass().getName() + "#" + methodName + "()");
        }
        method.setAccessible(true);
        return method.invoke(target);
    }

    @Test
    void rebuildsNonTomcatBootContextViaWebServerFactory(@TempDir Path directory) throws Exception {
        ServletWebServerApplicationContext context = new ServletWebServerApplicationContext();
        FakeBootWebServer oldServer = new FakeBootWebServer(18083, false);
        List<FakeBootWebServer> created = new ArrayList<>();
        List<Integer> initializerCounts = new ArrayList<>();
        context.registerBean(ServletWebServerFactory.class, () -> new ServletWebServerFactory() {
            @Override
            public org.springframework.boot.web.server.WebServer getWebServer(
                    ServletContextInitializer... initializers) {
                FakeBootWebServer server;
                if (created.isEmpty()) {
                    server = oldServer;
                } else {
                    String configuredPort = context.getEnvironment().getProperty("server.port");
                    int port = configuredPort == null ? 0 : Integer.parseInt(configuredPort.trim());
                    server = new FakeBootWebServer(port, false);
                }
                created.add(server);
                initializerCounts.add(initializers == null ? 0 : initializers.length);
                return server;
            }
        });
        EventCollector collector = new EventCollector();
        context.registerBean(EventCollector.class, () -> collector);
        context.refresh();
        opened.add(context);
        SpringContextRegistry.registerContext(context);
        assertSame(oldServer, context.getWebServer());
        assertTrue(oldServer.started);

        int newPort = freePort();
        Path properties = directory.resolve("application.properties");
        Files.writeString(properties, "server.port=" + newPort + "\n");

        assertDoesNotThrow(() -> SpringWebServerRefresher.refresh(List.of(properties)));

        assertEquals(2, created.size());
        FakeBootWebServer newServer = created.get(1);
        assertSame(newServer, context.getWebServer());
        assertEquals(newPort, newServer.getPort());
        assertTrue(newServer.started);
        assertTrue(oldServer.stopped);
        assertEquals(String.valueOf(newPort), context.getEnvironment().getProperty("server.port"));
        assertEquals(1, initializerCounts.get(1));
        assertTrue(collector.events.stream().anyMatch(event -> event.getWebServer() == newServer));
    }

    // ------------------------------------------------------------------
    // 真实嵌入式 Tomcat 上下文与网络辅助
    // ------------------------------------------------------------------

    private static String captureStderr(Runnable action) {
        PrintStream original = System.err;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            System.setErr(new PrintStream(output, true, StandardCharsets.UTF_8));
            action.run();
        } finally {
            System.setErr(original);
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    private ServletWebServerApplicationContext startWebContext() {
        ServletWebServerApplicationContext context = new ServletWebServerApplicationContext();
        context.registerBean(TomcatServletWebServerFactory.class, () -> {
            TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory();
            factory.setPort(0);
            return factory;
        });
        context.refresh();
        SpringContextRegistry.registerContext(context);
        opened.add(context);
        return context;
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static boolean canConnect(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String httpGetStatusLine(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 800);
            socket.setSoTimeout(1500);
            OutputStream out = socket.getOutputStream();
            out.write("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            return reader.readLine();
        } catch (Exception e) {
            return null;
        }
    }

    private static void assertPortResponds(int port) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        String status;
        while (true) {
            status = httpGetStatusLine(port);
            if (status != null && status.startsWith("HTTP/")) {
                return;
            }
            if (System.currentTimeMillis() >= deadline) {
                break;
            }
            Thread.sleep(50);
        }
        assertNotNull(status, "no HTTP response on port " + port);
        assertTrue(status.startsWith("HTTP/"), "unexpected response on port " + port + ": " + status);
    }

    private static void awaitNoListener(int port) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        while (canConnect(port) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(!canConnect(port), "old port " + port + " should no longer accept connections");
    }

    // ------------------------------------------------------------------
    // 测试桩：非 Tomcat / 抛异常 / 非 Boot 上下文
    // ------------------------------------------------------------------

    /** 测试用 WebServer 标记接口（简单名 WebServer，匹配反射字段类型判定）。 */
    interface WebServer {
        default int getPort() {
            return -1;
        }
    }

    /** 只有 webServer 字段的测试上下文（不启动真实 Web 容器）。 */
    static class StubWebContext extends AnnotationConfigApplicationContext {
        @SuppressWarnings("unused")
        private final WebServer webServer;

        StubWebContext(WebServer webServer) {
            this.webServer = webServer;
        }

        WebServer currentWebServer() {
            return webServer;
        }
    }

    /** 没有 getTomcat()，模拟 Jetty / Undertow 等非 Tomcat WebServer。 */
    static class NonTomcatWebServer implements WebServer {
    }

    /** getTomcat() 抛异常，模拟单个上下文操作失败。 */
    static class ThrowingTomcatWebServer implements WebServer {
        @SuppressWarnings("unused")
        public Object getTomcat() {
            throw new IllegalStateException("simulated tomcat access failure");
        }
    }

    /** 检查 Environment 是否包含 refresher 写入的 hotreload:web-server: 属性源（不受 SERVER_PORT 环境变量影响）。 */
    private static boolean hasHotReloadWebServerSource(org.springframework.core.env.Environment env) {
        if (env instanceof org.springframework.core.env.ConfigurableEnvironment configurable) {
            for (org.springframework.core.env.PropertySource<?> source : configurable.getPropertySources()) {
                if (source.getName().startsWith("hotreload:web-server:")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 支持方案 B 的可重建测试上下文：createWebServer() 从 Environment 读取新端口并返回新 server。 */
    static class RebuildableWebContext extends AnnotationConfigApplicationContext {
        private WebServer webServer;
        private final List<FakeWebServer> created = new ArrayList<>();
        private boolean failNewServerStart;

        RebuildableWebContext(WebServer webServer) {
            this.webServer = webServer;
        }

        void failNewServerStart(boolean failNewServerStart) {
            this.failNewServerStart = failNewServerStart;
        }

        @SuppressWarnings("unused")
        private WebServer createWebServer() {
            String configuredPort = getEnvironment().getProperty("server.port");
            int port = configuredPort == null ? 0 : Integer.parseInt(configuredPort.trim());
            FakeWebServer server = new FakeWebServer(port, failNewServerStart);
            created.add(server);
            return server;
        }

        WebServer currentWebServer() {
            return webServer;
        }

        List<FakeWebServer> createdServers() {
            return created;
        }
    }

    /** 测试用方案 B 新/旧 WebServer：记录 start/stop 并可模拟启动失败。 */
    static class FakeWebServer implements WebServer {
        private final int port;
        private final boolean failOnStart;
        volatile boolean started;
        volatile boolean stopped;

        FakeWebServer(int port) {
            this(port, false);
        }

        FakeWebServer(int port, boolean failOnStart) {
            this.port = port;
            this.failOnStart = failOnStart;
        }

        @Override
        public int getPort() {
            return port;
        }

        public void start() {
            if (failOnStart) {
                throw new IllegalStateException("simulated web server start failure");
            }
            started = true;
        }

        public void stop() {
            stopped = true;
        }
    }

    /** 真实 Boot 4 上下文测试用的非 Tomcat WebServer 实现。 */
    static class FakeBootWebServer implements org.springframework.boot.web.server.WebServer {
        private final int port;
        private final boolean failOnStart;
        volatile boolean started;
        volatile boolean stopped;

        FakeBootWebServer(int port, boolean failOnStart) {
            this.port = port;
            this.failOnStart = failOnStart;
        }

        @Override
        public int getPort() {
            return port;
        }

        @Override
        public void start() {
            if (failOnStart) {
                throw new IllegalStateException("simulated boot web server start failure");
            }
            started = true;
        }

        @Override
        public void stop() {
            stopped = true;
        }
    }

    /** 收集 Boot 发布的所有 WebServer 初始化事件。 */
    static class EventCollector implements ApplicationListener<WebServerInitializedEvent> {
        final List<WebServerInitializedEvent> events = new CopyOnWriteArrayList<>();

        @Override
        public void onApplicationEvent(WebServerInitializedEvent event) {
            events.add(event);
        }
    }
}
