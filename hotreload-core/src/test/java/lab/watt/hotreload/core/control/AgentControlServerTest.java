package lab.watt.hotreload.core.control;

import lab.watt.hotreload.core.HotReloadConfig;
import lab.watt.hotreload.core.ReloadCoordinator;
import lab.watt.hotreload.core.StatusReporter;
import lab.watt.hotreload.core.redefine.ClassRedefinitionEngine;
import lab.watt.hotreload.core.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 本地 HTTP 控制接口测试：覆盖 /status、/last-failure、/trigger、405/404 与端口释放。
 */
class AgentControlServerTest {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    @TempDir
    Path tempDir;

    private AgentControlServer startServer(int port, Path statusFile, Runnable trigger) throws Exception {
        AgentControlServer server = new AgentControlServer(port, "1.2.3-test", "enhanced",
                List.of(tempDir.resolve("classes"), tempDir.resolve("resources")), statusFile, trigger);
        server.start();
        return server;
    }

    @Test
    void statusReturnsJsonWithAgentInfoAndLastReload() throws Exception {
        Path statusFile = tempDir.resolve("status.properties");
        Files.writeString(statusFile, String.join("\n",
                "time=1700000000000",
                "seq=7",
                "status=failed",
                "mode=enhanced",
                "pid=999",
                "redefined=a.B,c.D",
                "resources=app.yml,static/app.js",
                "failed=a.B: boom; c.D: 不可重定义",
                "hints=a.B: 建议一; c.D: 需要 JBR"), StandardCharsets.UTF_8);
        try (AgentControlServer server = startServer(0, statusFile, () -> { })) {
            HttpResponse<String> response = request(server.port(), "GET", "/status");
            assertEquals(200, response.statusCode());
            assertJsonContentType(response);
            Map<String, Object> json = object(parse(response.body()));
            assertEquals("1.2.3-test", json.get("version"));
            assertEquals(ProcessHandle.current().pid(), ((Number) json.get("pid")).longValue());
            assertEquals("enhanced", json.get("mode"));
            assertEquals(List.of(tempDir.resolve("classes").toString(), tempDir.resolve("resources").toString()),
                    json.get("watchRoots"));
            assertEquals((long) server.port(), ((Number) json.get("controlPort")).longValue());
            assertEquals(0L, ((Number) json.get("triggerCount")).longValue());
            assertNull(json.get("lastTriggeredAt"));

            Map<String, Object> lastReload = object(json.get("lastReload"));
            assertEquals(true, lastReload.get("available"));
            assertEquals("failed", lastReload.get("status"));
            assertEquals(1700000000000L, ((Number) lastReload.get("time")).longValue());
            assertEquals(7L, ((Number) lastReload.get("seq")).longValue());
            assertEquals(List.of("a.B", "c.D"), lastReload.get("redefined"));
            assertEquals(List.of("app.yml", "static/app.js"), lastReload.get("resources"));
            assertEquals(List.of("a.B: boom", "c.D: 不可重定义"), lastReload.get("failed"));
            assertEquals(List.of("a.B: 建议一", "c.D: 需要 JBR"), lastReload.get("hints"));
            assertEquals(List.of(), lastReload.get("outcomes"));
        }
    }

    @Test
    void statusAndLastFailureIncludeOutcomes() throws Exception {
        Path statusFile = tempDir.resolve("status.properties");
        Files.writeString(statusFile, String.join("\n",
                "time=1700000003000",
                "seq=10",
                "status=failed",
                "mode=enhanced",
                "pid=1",
                "redefined=a.B",
                "resources=",
                "failed=c.D: boom",
                "hints=c.D: 需要 JBR",
                "outcomes=a.B|applied|redefined; c.D|rejected|boom；需要 JBR; e.F|skipped|unchanged or not loaded"),
                StandardCharsets.UTF_8);
        try (AgentControlServer server = startServer(0, statusFile, () -> { })) {
            int port = server.port();
            Map<String, Object> status = object(parse(request(port, "GET", "/status").body()));
            Map<String, Object> lastReload = object(status.get("lastReload"));
            assertEquals(List.of(
                    Map.of("className", "a.B", "status", "applied", "reason", "redefined"),
                    Map.of("className", "c.D", "status", "rejected", "reason", "boom；需要 JBR"),
                    Map.of("className", "e.F", "status", "skipped", "reason", "unchanged or not loaded")),
                    lastReload.get("outcomes"));

            Map<String, Object> failure = object(parse(request(port, "GET", "/last-failure").body()));
            assertEquals(true, failure.get("hasFailure"));
            assertEquals(List.of("c.D: boom"), failure.get("failed"));
            assertEquals(List.of(
                    Map.of("className", "a.B", "status", "applied", "reason", "redefined"),
                    Map.of("className", "c.D", "status", "rejected", "reason", "boom；需要 JBR"),
                    Map.of("className", "e.F", "status", "skipped", "reason", "unchanged or not loaded")),
                    failure.get("outcomes"));
        }
    }

    @Test
    void statusWithoutStatusFileReturnsUnavailableReload() throws Exception {
        try (AgentControlServer server = startServer(0, null, () -> { })) {
            Map<String, Object> json = object(parse(request(server.port(), "GET", "/status").body()));
            Map<String, Object> lastReload = object(json.get("lastReload"));
            assertEquals(false, lastReload.get("available"));
            assertEquals("unknown", lastReload.get("status"));
            assertEquals(List.of(), lastReload.get("redefined"));
            assertEquals(List.of(), lastReload.get("resources"));
            assertEquals(List.of(), lastReload.get("failed"));
            assertEquals(List.of(), lastReload.get("hints"));
            assertEquals(List.of(), lastReload.get("outcomes"));
        }
    }

    @Test
    void statusExposesLastReloadTimingsAndStartupTimings() throws Exception {
        Path statusFile = tempDir.resolve("status.properties");
        Files.writeString(statusFile, String.join("\n",
                "time=1700000000000",
                "seq=11",
                "status=reloaded",
                "mode=enhanced",
                "pid=1",
                "redefined=a.B",
                "resources=",
                "failed=",
                "hints=",
                "outcomes=",
                "timings.debounce=400",
                "timings.collect=1",
                "timings.engine=80",
                "timings.safetyGate=10",
                "timings.phaseA=30",
                "timings.phaseB=5",
                "timings.phaseC=20",
                "timings.plugins=8",
                "timings.total=123",
                "timings.pluginCount=2",
                "timings.pluginNames=livereload,spring",
                "timings.pluginTimes=2,6",
                "startupTimings=config=1,plugins=2,watch=3,control=4"), StandardCharsets.UTF_8);
        try (AgentControlServer server = startServer(0, statusFile, () -> { })) {
            Map<String, Object> json = object(parse(request(server.port(), "GET", "/status").body()));
            Map<String, Object> lastReload = object(json.get("lastReload"));
            Map<String, Object> timings = object(lastReload.get("timings"));
            assertEquals(400L, ((Number) timings.get("debounce")).longValue());
            assertEquals(80L, ((Number) timings.get("engine")).longValue());
            assertEquals(10L, ((Number) timings.get("safetyGate")).longValue());
            assertEquals(30L, ((Number) timings.get("phaseA")).longValue());
            assertEquals(5L, ((Number) timings.get("phaseB")).longValue());
            assertEquals(20L, ((Number) timings.get("phaseC")).longValue());
            assertEquals(8L, ((Number) timings.get("pluginRefresh")).longValue());
            assertEquals(123L, ((Number) timings.get("total")).longValue());
            assertEquals(List.of(
                    Map.of("name", "livereload", "ms", 2L),
                    Map.of("name", "spring", "ms", 6L)),
                    timings.get("plugins"));
            assertEquals("config=1,plugins=2,watch=3,control=4", json.get("startupTimings"));
        }
    }

    @Test
    void lastFailureReturnsFailureDetailsAndEmptyWhenNone() throws Exception {
        Path statusFile = tempDir.resolve("status.properties");
        try (AgentControlServer server = startServer(0, statusFile, () -> { })) {
            int port = server.port();
            Map<String, Object> none = object(parse(request(port, "GET", "/last-failure").body()));
            assertEquals(false, none.get("available"));
            assertEquals(false, none.get("hasFailure"));
            assertEquals("unknown", none.get("status"));
            assertEquals(List.of(), none.get("failed"));
            assertEquals(List.of(), none.get("hints"));
            assertEquals(List.of(), none.get("outcomes"));

            Files.writeString(statusFile, String.join("\n",
                    "time=1700000001000",
                    "seq=8",
                    "status=failed",
                    "mode=enhanced",
                    "pid=1",
                    "redefined=",
                    "resources=app.yml",
                    "failed=a.B: boom",
                    "hints=a.B: 请重启"), StandardCharsets.UTF_8);
            HttpResponse<String> failedResponse = request(port, "GET", "/last-failure");
            assertEquals(200, failedResponse.statusCode());
            assertJsonContentType(failedResponse);
            Map<String, Object> failed = object(parse(failedResponse.body()));
            assertEquals(true, failed.get("available"));
            assertEquals(true, failed.get("hasFailure"));
            assertEquals(1700000001000L, ((Number) failed.get("time")).longValue());
            assertEquals(8L, ((Number) failed.get("seq")).longValue());
            assertEquals(List.of("a.B: boom"), failed.get("failed"));
            assertEquals(List.of("a.B: 请重启"), failed.get("hints"));
            assertEquals(List.of("app.yml"), failed.get("resources"));

            Files.writeString(statusFile, String.join("\n",
                    "time=1700000002000",
                    "seq=9",
                    "status=reloaded",
                    "mode=enhanced",
                    "pid=1",
                    "redefined=a.B",
                    "resources=",
                    "failed=",
                    "hints="), StandardCharsets.UTF_8);
            Map<String, Object> reloaded = object(parse(request(port, "GET", "/last-failure").body()));
            assertEquals(true, reloaded.get("available"));
            assertEquals(false, reloaded.get("hasFailure"));
            assertEquals("reloaded", reloaded.get("status"));
            assertEquals(List.of(), reloaded.get("failed"));
            assertEquals(List.of(), reloaded.get("hints"));
        }
    }

    @Test
    void postTriggerInvokesCallbackAndReturnsJson() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (AgentControlServer server = startServer(0, null, calls::incrementAndGet)) {
            int port = server.port();
            HttpResponse<String> response = request(port, "POST", "/trigger");
            assertEquals(200, response.statusCode());
            assertJsonContentType(response);
            Map<String, Object> json = object(parse(response.body()));
            assertEquals(true, json.get("triggered"));
            assertEquals(1L, ((Number) json.get("triggerCount")).longValue());
            assertNotNull(json.get("time"));
            assertEquals(1, calls.get());

            Map<String, Object> status = object(parse(request(port, "GET", "/status").body()));
            assertEquals(1L, ((Number) status.get("triggerCount")).longValue());
            assertNotNull(status.get("lastTriggeredAt"));

            assertEquals(200, request(port, "POST", "/trigger").statusCode());
            assertEquals(2, calls.get());
        }
    }

    @Test
    void triggerFailureIsIsolatedAndKeepsServerAlive() throws Exception {
        try (AgentControlServer server = startServer(0, null, () -> {
            throw new IllegalStateException("watcher not running");
        })) {
            HttpResponse<String> response = request(server.port(), "POST", "/trigger");
            assertEquals(500, response.statusCode());
            assertJsonContentType(response);
            Map<String, Object> json = object(parse(response.body()));
            assertEquals(false, json.get("triggered"));
            assertTrue(String.valueOf(json.get("error")).contains("watcher not running"));
            assertEquals(200, request(server.port(), "GET", "/status").statusCode());
        }
    }

    @Test
    void triggerWithoutActionReturns503Json() throws Exception {
        try (AgentControlServer server = startServer(0, null, null)) {
            HttpResponse<String> response = request(server.port(), "POST", "/trigger");
            assertEquals(503, response.statusCode());
            assertJsonContentType(response);
            Map<String, Object> json = object(parse(response.body()));
            assertEquals(false, json.get("triggered"));
            assertTrue(String.valueOf(json.get("error")).contains("not running"));
        }
    }

    @Test
    void getTriggerReturns405Json() throws Exception {
        try (AgentControlServer server = startServer(0, null, () -> { })) {
            HttpResponse<String> response = request(server.port(), "GET", "/trigger");
            assertEquals(405, response.statusCode());
            assertJsonContentType(response);
            assertEquals("POST", response.headers().firstValue("Allow").orElse(""));
            Map<String, Object> json = object(parse(response.body()));
            assertTrue(String.valueOf(json.get("error")).contains("POST"));
        }
    }

    @Test
    void nonGetOnStatusAndLastFailureReturns405() throws Exception {
        try (AgentControlServer server = startServer(0, null, () -> { })) {
            int port = server.port();
            HttpResponse<String> status = request(port, "POST", "/status");
            assertEquals(405, status.statusCode());
            assertJsonContentType(status);
            assertEquals("GET", status.headers().firstValue("Allow").orElse(""));
            HttpResponse<String> lastFailure = request(port, "POST", "/last-failure");
            assertEquals(405, lastFailure.statusCode());
            assertJsonContentType(lastFailure);
        }
    }

    @Test
    void unknownPathReturns404Json() throws Exception {
        try (AgentControlServer server = startServer(0, null, () -> { })) {
            for (String method : List.of("GET", "POST")) {
                HttpResponse<String> response = request(server.port(), method, "/unknown/path");
                assertEquals(404, response.statusCode());
                assertJsonContentType(response);
                Map<String, Object> json = object(parse(response.body()));
                assertTrue(String.valueOf(json.get("error")).contains("/unknown/path"));
            }
        }
    }

    @Test
    void closeReleasesPort() throws Exception {
        AgentControlServer first = startServer(0, null, () -> { });
        int port = first.port();
        first.close();
        first.close(); // 幂等
        // 未产生连接，关闭后同一端口应可立即重新绑定并正常响应
        try (AgentControlServer second = startServer(port, null, () -> { })) {
            assertEquals(port, second.port());
            assertEquals(200, request(port, "GET", "/status").statusCode());
        }
    }

    @Test
    void closedServerStopsAcceptingConnections() throws Exception {
        AgentControlServer server = startServer(0, null, () -> { });
        int port = server.port();
        assertEquals(200, request(port, "GET", "/status").statusCode());
        server.close();
        assertThrows(IOException.class, () -> request(port, "GET", "/status"));
    }

    @Test
    void postAwaitReturnsCompletedFalseWhenNoFlushYet() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Path statusFile = tempDir.resolve("status.properties");
        System.setProperty("hotreload.watch", root.toString());
        System.setProperty("hotreload.debounce", "100");
        System.setProperty("hotreload.status-file", statusFile.toString());
        System.setProperty("hotreload.reset-statics", "false");
        HotReloadConfig config = HotReloadConfig.load();
        StatusReporter.configure(statusFile, "standard");
        ClassRedefinitionEngine engine = new ClassRedefinitionEngine(
                stubInstrumentation(), List.of(root));
        ReloadCoordinator coordinator = new ReloadCoordinator(config, engine, new PluginManager(null));
        try (AgentControlServer server = new AgentControlServer(0, "1.2.3-test", "enhanced",
                List.of(root), statusFile, () -> { }, null, coordinator)) {
            server.start();
            int port = server.port();
            String body = "{\"generation\":0,\"timeoutMs\":2000}";
            HttpResponse<String> response = requestPost(port, "/await", body);
            assertEquals(200, response.statusCode());
            assertJsonContentType(response);
            Map<String, Object> json = object(parse(response.body()));
            assertEquals(false, json.get("completed"));
            assertEquals(0, ((Number) json.get("applied")).intValue());
        } finally {
            coordinator.close();
            System.clearProperty("hotreload.watch");
            System.clearProperty("hotreload.debounce");
            System.clearProperty("hotreload.status-file");
            System.clearProperty("hotreload.reset-statics");
        }
    }

    @Test
    void postAwaitWithoutCoordinatorReturns503() throws Exception {
        try (AgentControlServer server = startServer(0, null, () -> { })) {
            HttpResponse<String> response = requestPost(server.port(), "/await", "{\"generation\":0}");
            assertEquals(503, response.statusCode());
            Map<String, Object> json = object(parse(response.body()));
            assertTrue(String.valueOf(json.get("error")).contains("coordinator"));
        }
    }

    @Test
    void getAwaitReturns405() throws Exception {
        try (AgentControlServer server = startServer(0, null, () -> { })) {
            HttpResponse<String> response = request(server.port(), "GET", "/await");
            assertEquals(405, response.statusCode());
            assertEquals("POST", response.headers().firstValue("Allow").orElse(""));
        }
    }

    private static Instrumentation stubInstrumentation() {
        return (Instrumentation) java.lang.reflect.Proxy.newProxyInstance(
                Instrumentation.class.getClassLoader(),
                new Class<?>[]{Instrumentation.class}, (proxy, method, args) -> {
                    Class<?> returnType = method.getReturnType();
                    if (returnType == boolean.class) {
                        return false;
                    }
                    if (returnType == int.class) {
                        return 0;
                    }
                    if (returnType == long.class) {
                        return 0L;
                    }
                    if (returnType == void.class) {
                        return null;
                    }
                    if (returnType.isArray()) {
                        return java.lang.reflect.Array.newInstance(returnType.getComponentType(), 0);
                    }
                    return null;
                });
    }

    private static HttpResponse<String> requestPost(int port, String path, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static void assertJsonContentType(HttpResponse<String> response) {
        assertEquals(AgentControlServer.CONTENT_TYPE,
                response.headers().firstValue("Content-Type").orElse(""));
    }

    private static HttpResponse<String> request(int port, String method, String path) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json");
        if ("POST".equals(method)) {
            builder.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            builder.GET();
        }
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        assertTrue(value instanceof Map, "应为 JSON 对象: " + value);
        return (Map<String, Object>) value;
    }

    private static Object parse(String json) {
        int[] pos = {0};
        Object value = parseValue(json, pos);
        skipWhitespace(json, pos);
        assertEquals(json.length(), pos[0], "JSON 未完全解析: " + json);
        return value;
    }

    private static Object parseValue(String s, int[] pos) {
        skipWhitespace(s, pos);
        char c = s.charAt(pos[0]);
        if (c == '{') {
            pos[0]++;
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace(s, pos);
            if (s.charAt(pos[0]) == '}') {
                pos[0]++;
                return map;
            }
            while (true) {
                skipWhitespace(s, pos);
                String key = parseString(s, pos);
                skipWhitespace(s, pos);
                assertEquals(':', s.charAt(pos[0]++));
                map.put(key, parseValue(s, pos));
                skipWhitespace(s, pos);
                char sep = s.charAt(pos[0]++);
                if (sep == '}') {
                    return map;
                }
                assertEquals(',', sep);
            }
        }
        if (c == '[') {
            pos[0]++;
            List<Object> list = new ArrayList<>();
            skipWhitespace(s, pos);
            if (s.charAt(pos[0]) == ']') {
                pos[0]++;
                return list;
            }
            while (true) {
                list.add(parseValue(s, pos));
                skipWhitespace(s, pos);
                char sep = s.charAt(pos[0]++);
                if (sep == ']') {
                    return list;
                }
                assertEquals(',', sep);
            }
        }
        if (c == '"') {
            return parseString(s, pos);
        }
        if (s.startsWith("true", pos[0])) {
            pos[0] += 4;
            return Boolean.TRUE;
        }
        if (s.startsWith("false", pos[0])) {
            pos[0] += 5;
            return Boolean.FALSE;
        }
        if (s.startsWith("null", pos[0])) {
            pos[0] += 4;
            return null;
        }
        int start = pos[0];
        while (pos[0] < s.length() && "-+.eE0123456789".indexOf(s.charAt(pos[0])) >= 0) {
            pos[0]++;
        }
        String raw = s.substring(start, pos[0]);
        if (raw.contains(".") || raw.contains("e") || raw.contains("E")) {
            return Double.parseDouble(raw);
        }
        return Long.parseLong(raw);
    }

    private static String parseString(String s, int[] pos) {
        assertEquals('"', s.charAt(pos[0]++));
        StringBuilder sb = new StringBuilder();
        while (true) {
            char c = s.charAt(pos[0]++);
            if (c == '"') {
                return sb.toString();
            }
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            char esc = s.charAt(pos[0]++);
            switch (esc) {
                case '"', '\\', '/' -> sb.append(esc);
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    sb.append((char) Integer.parseInt(s.substring(pos[0], pos[0] + 4), 16));
                    pos[0] += 4;
                }
                default -> throw new AssertionError("unexpected escape: " + esc);
            }
        }
    }

    private static void skipWhitespace(String s, int[] pos) {
        while (pos[0] < s.length()) {
            char c = s.charAt(pos[0]);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                pos[0]++;
            } else {
                break;
            }
        }
    }
}
