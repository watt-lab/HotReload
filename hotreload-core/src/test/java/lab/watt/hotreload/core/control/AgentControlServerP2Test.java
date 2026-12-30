package lab.watt.hotreload.core.control;

import lab.watt.hotreload.core.debug.DebugToolkit;
import lab.watt.hotreload.core.debug.SqlMonitor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 控制面 P2 路由测试：/reload、/invoke、/groovy、/sql、/sql/clear 与 X-HotReload-Token 校验。
 */
class AgentControlServerP2Test {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    private static final String TOKEN = "top-secret-token";

    @TempDir
    Path tempDir;

    @AfterEach
    void clearSqlMonitor() {
        SqlMonitor.clear();
    }

    public static class Fixture {

        public static int add(int a, int b) {
            return a + b;
        }

        public static String echo(String value) {
            return value;
        }

        public static String fail() {
            throw new IllegalStateException("http boom");
        }
    }

    private AgentControlServer start(List<Path> roots, Runnable trigger, String token) throws Exception {
        AgentControlServer server = new AgentControlServer(0, "1.2.3-test", "enhanced",
                roots, null, trigger, token);
        server.start();
        return server;
    }

    // ------------------------------------------------------------------ /reload

    @Test
    void reloadWritesClassAndResourceAndTriggersRescan() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes-root"));
        AtomicInteger triggers = new AtomicInteger();
        byte[] classBytes = new byte[]{1, 2, 3, 4};
        byte[] resourceBytes = "<mapper/>".getBytes(StandardCharsets.UTF_8);

        Map<String, Object> classEntry = new LinkedHashMap<>();
        classEntry.put("name", "com.example.Foo");
        classEntry.put("bytes", Base64.getEncoder().encodeToString(classBytes));
        Map<String, Object> resourceEntry = new LinkedHashMap<>();
        resourceEntry.put("path", "mapper/UserMapper.xml");
        resourceEntry.put("bytes", Base64.getEncoder().encodeToString(resourceBytes));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("classes", List.of(classEntry));
        body.put("resources", List.of(resourceEntry));

        try (AgentControlServer server = start(List.of(root), triggers::incrementAndGet, null)) {
            HttpResponse<String> response = send(server.port(), "POST", "/reload", body, Map.of());
            assertEquals(200, response.statusCode());
            assertJsonContentType(response);
            Map<String, Object> json = object(parse(response.body()));
            assertEquals(true, json.get("ok"));
            assertEquals(List.of("com.example.Foo"), json.get("classes"));
            assertEquals(List.of("mapper/UserMapper.xml"), json.get("resources"));
            assertEquals(true, json.get("triggered"));
            assertEquals(1, triggers.get());

            assertArrayEquals(classBytes, Files.readAllBytes(root.resolve("com/example/Foo.class")));
            assertArrayEquals(resourceBytes, Files.readAllBytes(root.resolve("mapper/UserMapper.xml")));
        }
    }

    @Test
    void reloadAllowsEmptyOrMissingArraysAndStillTriggers() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes-root"));
        AtomicInteger triggers = new AtomicInteger();
        try (AgentControlServer server = start(List.of(root), triggers::incrementAndGet, null)) {
            HttpResponse<String> response = send(server.port(), "POST", "/reload", Map.of(), Map.of());
            assertEquals(200, response.statusCode());
            Map<String, Object> json = object(parse(response.body()));
            assertEquals(true, json.get("ok"));
            assertEquals(List.of(), json.get("classes"));
            assertEquals(List.of(), json.get("resources"));
            assertEquals(true, json.get("triggered"));
            assertEquals(1, triggers.get());
        }
    }

    @Test
    void reloadRejectsInvalidNamesPathsAndBase64() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes-root"));
        AtomicInteger triggers = new AtomicInteger();
        String validBytes = Base64.getEncoder().encodeToString(new byte[]{1});

        Map<String, Object> traversalClass = Map.of("name", "../evil.Evil", "bytes", validBytes);
        Map<String, Object> absoluteClass = Map.of("name", "/tmp/Evil", "bytes", validBytes);
        Map<String, Object> emptyClass = Map.of("name", " ", "bytes", validBytes);
        Map<String, Object> traversalResource = Map.of("path", "../evil.txt", "bytes", validBytes);
        Map<String, Object> nestedTraversal = Map.of("path", "a/../../evil.txt", "bytes", validBytes);
        Map<String, Object> absoluteResource = Map.of("path", "/etc/evil.txt", "bytes", validBytes);
        Map<String, Object> windowsAbsolute = Map.of("path", "C:/evil.txt", "bytes", validBytes);
        Map<String, Object> windowsBackslash = Map.of("path", "..\\evil.txt", "bytes", validBytes);
        Map<String, Object> emptyResource = Map.of("path", "", "bytes", validBytes);
        Map<String, Object> badBase64Class = Map.of("name", "com.example.Foo", "bytes", "not-base64!!!");
        Map<String, Object> missingBytes = Map.of("name", "com.example.Foo");

        List<Map<String, Object>> bodies = List.of(
                Map.of("classes", List.of(traversalClass)),
                Map.of("classes", List.of(absoluteClass)),
                Map.of("classes", List.of(emptyClass)),
                Map.of("resources", List.of(traversalResource)),
                Map.of("resources", List.of(nestedTraversal)),
                Map.of("resources", List.of(absoluteResource)),
                Map.of("resources", List.of(windowsAbsolute)),
                Map.of("resources", List.of(windowsBackslash)),
                Map.of("resources", List.of(emptyResource)),
                Map.of("classes", List.of(badBase64Class)),
                Map.of("classes", List.of(missingBytes)),
                Map.of("classes", "not-an-array"));

        try (AgentControlServer server = start(List.of(root), triggers::incrementAndGet, null)) {
            for (Map<String, Object> body : bodies) {
                HttpResponse<String> response = send(server.port(), "POST", "/reload", body, Map.of());
                assertEquals(400, response.statusCode(), "应拒绝请求体: " + body);
                assertJsonContentType(response);
                Map<String, Object> json = object(parse(response.body()));
                assertEquals(false, json.get("ok"));
                assertTrue(String.valueOf(json.get("error")).length() > 0);
            }
            // 非法 JSON / 空请求体 / 非对象
            assertEquals(400, sendRaw(server.port(), "POST", "/reload", "{bad json", Map.of()).statusCode());
            assertEquals(400, sendRaw(server.port(), "POST", "/reload", "", Map.of()).statusCode());
            assertEquals(400, sendRaw(server.port(), "POST", "/reload", "[]", Map.of()).statusCode());

            assertEquals(0, triggers.get(), "非法请求不应触发 rescan");
            try (var listing = Files.list(root)) {
                assertEquals(0, listing.count(), "非法请求不应写入任何文件");
            }
            assertFalse(Files.exists(tempDir.resolve("evil.Evil")));
            assertFalse(Files.exists(tempDir.resolve("evil.txt")));
        }
    }

    @Test
    void reloadWithoutWatchRootsOrTriggerReturns503() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes-root"));
        String bytes = Base64.getEncoder().encodeToString(new byte[]{1});
        Map<String, Object> body = Map.of("classes",
                List.of(Map.of("name", "com.example.Foo", "bytes", bytes)));

        try (AgentControlServer noRoots = start(List.of(), () -> { }, null)) {
            HttpResponse<String> response = send(noRoots.port(), "POST", "/reload", body, Map.of());
            assertEquals(503, response.statusCode());
            assertEquals(false, object(parse(response.body())).get("ok"));
        }
        try (AgentControlServer noTrigger = start(List.of(root), null, null)) {
            HttpResponse<String> response = send(noTrigger.port(), "POST", "/reload", body, Map.of());
            assertEquals(503, response.statusCode());
            assertTrue(String.valueOf(object(parse(response.body())).get("error")).contains("not running"));
            assertFalse(Files.exists(root.resolve("com/example/Foo.class")), "无 trigger 时不应写入文件");
        }
    }

    @Test
    void reloadTriggerFailureReturns500() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes-root"));
        String bytes = Base64.getEncoder().encodeToString(new byte[]{9});
        Map<String, Object> body = Map.of("classes",
                List.of(Map.of("name", "com.example.Bar", "bytes", bytes)));
        try (AgentControlServer server = start(List.of(root), () -> {
            throw new IllegalStateException("watcher not running");
        }, null)) {
            HttpResponse<String> response = send(server.port(), "POST", "/reload", body, Map.of());
            assertEquals(500, response.statusCode());
            Map<String, Object> json = object(parse(response.body()));
            assertEquals(false, json.get("ok"));
            assertTrue(String.valueOf(json.get("error")).contains("watcher not running"));
        }
    }

    // ------------------------------------------------------------------ token

    @Test
    void controlTokenRequiredForWriteEndpoints() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes-root"));
        AtomicInteger triggers = new AtomicInteger();
        try (AgentControlServer server = start(List.of(root), triggers::incrementAndGet, TOKEN)) {
            int port = server.port();
            List<String[]> writeEndpoints = List.of(
                    new String[]{"/reload", "{}"},
                    new String[]{"/invoke", "{\"className\":\"" + Fixture.class.getName() + "\",\"method\":\"echo\",\"args\":[\"x\"]}"},
                    new String[]{"/groovy", "{\"script\":\"\"}"},
                    new String[]{"/sql/clear", "{}"});

            for (String[] endpoint : writeEndpoints) {
                HttpResponse<String> missing = sendRaw(port, "POST", endpoint[0], endpoint[1], Map.of());
                assertEquals(401, missing.statusCode(), "缺少 token 应返回 401: " + endpoint[0]);
                assertJsonContentType(missing);
                Map<String, Object> json = object(parse(missing.body()));
                assertEquals(false, json.get("ok"));
                assertTrue(String.valueOf(json.get("error")).contains("X-HotReload-Token"));

                HttpResponse<String> wrong = sendRaw(port, "POST", endpoint[0], endpoint[1],
                        Map.of("X-HotReload-Token", "wrong"));
                assertEquals(401, wrong.statusCode(), "错误 token 应返回 401: " + endpoint[0]);
            }
            assertEquals(0, triggers.get());

            Map<String, String> auth = Map.of("X-HotReload-Token", TOKEN);
            assertEquals(200, sendRaw(port, "POST", "/reload", "{}", auth).statusCode());
            assertEquals(200, sendRaw(port, "POST", "/invoke",
                    "{\"className\":\"" + Fixture.class.getName() + "\",\"method\":\"echo\",\"args\":[\"x\"]}",
                    auth).statusCode());
            // 带正确 token 后进入业务校验：空脚本 → 400 而非 401
            assertEquals(400, sendRaw(port, "POST", "/groovy", "{\"script\":\"\"}", auth).statusCode());
            assertEquals(200, sendRaw(port, "POST", "/sql/clear", "{}", auth).statusCode());
            assertEquals(1, triggers.get());

            // GET 只读接口不要求 token
            assertEquals(200, sendRaw(port, "GET", "/status", null, Map.of()).statusCode());
            assertEquals(200, sendRaw(port, "GET", "/sql", null, Map.of()).statusCode());
            // 兼容：/trigger 保持原有行为不强制 token
            assertEquals(200, sendRaw(port, "POST", "/trigger", null, Map.of()).statusCode());
        }
    }

    @Test
    void noTokenConfiguredAllowsWriteEndpointsWithoutHeader() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes-root"));
        try (AgentControlServer server = start(List.of(root), () -> { }, null)) {
            HttpResponse<String> response = sendRaw(server.port(), "POST", "/sql/clear", "{}", Map.of());
            assertEquals(200, response.statusCode());
            assertEquals(true, object(parse(response.body())).get("ok"));
        }
    }

    // ------------------------------------------------------------------ /invoke

    @Test
    void invokeEndpointCallsStaticMethodAndReportsErrors() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes-root"));
        try (AgentControlServer server = start(List.of(root), () -> { }, null)) {
            int port = server.port();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("className", Fixture.class.getName());
            body.put("method", "add");
            body.put("args", List.of(4, 6));
            HttpResponse<String> response = send(port, "POST", "/invoke", body, Map.of());
            assertEquals(200, response.statusCode());
            assertJsonContentType(response);
            Map<String, Object> json = object(parse(response.body()));
            assertEquals(true, json.get("ok"));
            assertEquals("10", json.get("result"));
            assertEquals("java.lang.Integer", json.get("resultType"));
            assertTrue(((Number) json.get("elapsedMs")).longValue() >= 0L);

            HttpResponse<String> notFound = send(port, "POST", "/invoke",
                    Map.of("className", Fixture.class.getName(), "method", "missing", "args", List.of()), Map.of());
            assertEquals(404, notFound.statusCode());
            assertEquals(false, object(parse(notFound.body())).get("ok"));

            HttpResponse<String> noClass = send(port, "POST", "/invoke",
                    Map.of("className", "no.such.Clazz", "method", "x"), Map.of());
            assertEquals(404, noClass.statusCode());

            HttpResponse<String> missingParams = send(port, "POST", "/invoke",
                    Map.of("method", "add"), Map.of());
            assertEquals(400, missingParams.statusCode());

            HttpResponse<String> badArgs = send(port, "POST", "/invoke",
                    Map.of("className", Fixture.class.getName(), "method", "add", "args", List.of("x", "y")), Map.of());
            assertEquals(400, badArgs.statusCode());

            HttpResponse<String> thrown = send(port, "POST", "/invoke",
                    Map.of("className", Fixture.class.getName(), "method", "fail"), Map.of());
            assertEquals(500, thrown.statusCode());
            assertTrue(String.valueOf(object(parse(thrown.body())).get("error")).contains("http boom"));
        }
    }

    // ------------------------------------------------------------------ /groovy

    @Test
    void groovyEndpointReturns501WhenGroovyMissingAnd400OnEmptyScript() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes-root"));
        try (AgentControlServer server = start(List.of(root), () -> { }, null)) {
            int port = server.port();
            HttpResponse<String> missing = send(port, "POST", "/groovy", Map.of("script", "1 + 1"), Map.of());
            assertEquals(501, missing.statusCode());
            assertJsonContentType(missing);
            Map<String, Object> json = object(parse(missing.body()));
            assertEquals(false, json.get("ok"));
            assertTrue(String.valueOf(json.get("error")).contains("Groovy is not on the classpath"));

            HttpResponse<String> empty = send(port, "POST", "/groovy", Map.of("script", "  "), Map.of());
            assertEquals(400, empty.statusCode());
            assertEquals(false, object(parse(empty.body())).get("ok"));

            assertEquals(400, sendRaw(port, "POST", "/groovy", "{bad", Map.of()).statusCode());
        }
    }

    // ------------------------------------------------------------------ /sql

    @Test
    void sqlEndpointReturnsRecordsInNewestFirstOrderAndClears() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes-root"));
        SqlMonitor.clear();
        SqlMonitor.record("SELECT 1", 2_000_000L);
        SqlMonitor.record("SELECT 2", 4_500_000L);

        try (AgentControlServer server = start(List.of(root), () -> { }, null)) {
            int port = server.port();
            HttpResponse<String> response = sendRaw(port, "GET", "/sql", null, Map.of());
            assertEquals(200, response.statusCode());
            assertJsonContentType(response);
            Map<String, Object> json = object(parse(response.body()));
            assertEquals(true, json.get("ok"));
            assertEquals(200L, ((Number) json.get("capacity")).longValue());
            List<?> records = (List<?>) json.get("records");
            assertEquals(2, records.size());

            Map<?, ?> newest = (Map<?, ?>) records.get(0);
            assertEquals("SELECT 2", newest.get("sql"));
            assertEquals(4.5, ((Number) newest.get("elapsedMs")).doubleValue(), 0.0001);
            assertTrue(((Number) newest.get("time")).longValue() > 0L);
            Map<?, ?> older = (Map<?, ?>) records.get(1);
            assertEquals("SELECT 1", older.get("sql"));
            assertEquals(2.0, ((Number) older.get("elapsedMs")).doubleValue(), 0.0001);

            HttpResponse<String> clear = sendRaw(port, "POST", "/sql/clear", "{}", Map.of());
            assertEquals(200, clear.statusCode());
            assertEquals(true, object(parse(clear.body())).get("ok"));

            Map<String, Object> afterClear = object(parse(sendRaw(port, "GET", "/sql", null, Map.of()).body()));
            assertEquals(List.of(), afterClear.get("records"));
        }
    }

    // ------------------------------------------------------------------ 方法不匹配

    @Test
    void newRoutesReturn405WithAllowHeaderOnWrongMethod() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes-root"));
        try (AgentControlServer server = start(List.of(root), () -> { }, null)) {
            int port = server.port();
            for (String path : List.of("/reload", "/invoke", "/groovy", "/sql/clear")) {
                HttpResponse<String> response = sendRaw(port, "GET", path, null, Map.of());
                assertEquals(405, response.statusCode(), path);
                assertJsonContentType(response);
                assertEquals("POST", response.headers().firstValue("Allow").orElse(""), path);
            }
            HttpResponse<String> sqlPost = sendRaw(port, "POST", "/sql", "{}", Map.of());
            assertEquals(405, sqlPost.statusCode());
            assertEquals("GET", sqlPost.headers().firstValue("Allow").orElse(""));
        }
    }

    // ------------------------------------------------------------------ 辅助

    private static void assertJsonContentType(HttpResponse<String> response) {
        assertEquals(AgentControlServer.CONTENT_TYPE,
                response.headers().firstValue("Content-Type").orElse(""));
    }

    private static HttpResponse<String> send(int port, String method, String path,
                                             Object jsonBody, Map<String, String> headers) throws Exception {
        StringBuilder sb = new StringBuilder();
        writeJson(jsonBody, sb);
        return sendRaw(port, method, path, sb.toString(), headers);
    }

    private static HttpResponse<String> sendRaw(int port, String method, String path,
                                                String body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json");
        headers.forEach(builder::header);
        if ("POST".equals(method)) {
            if (body == null) {
                builder.POST(HttpRequest.BodyPublishers.noBody());
            } else {
                builder.header("Content-Type", "application/json; charset=utf-8");
                builder.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            }
        } else {
            builder.GET();
        }
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String writeJson(Object value) {
        StringBuilder sb = new StringBuilder();
        writeJson(value, sb);
        return sb.toString();
    }

    private static void writeJson(Object value, StringBuilder sb) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String text) {
            sb.append('"').append(text.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        } else if (value instanceof Boolean || value instanceof Number) {
            sb.append(value);
        } else if (value instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeJson(String.valueOf(entry.getKey()), sb);
                sb.append(':');
                writeJson(entry.getValue(), sb);
            }
            sb.append('}');
        } else if (value instanceof Iterable<?> iterable) {
            sb.append('[');
            boolean first = true;
            for (Object item : iterable) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeJson(item, sb);
            }
            sb.append(']');
        } else {
            writeJson(value.toString(), sb);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        assertTrue(value instanceof Map, "应为 JSON 对象: " + value);
        return (Map<String, Object>) value;
    }

    private static Object parse(String json) {
        try {
            return DebugToolkit.parseJson(json);
        } catch (DebugToolkit.DebugException e) {
            throw new AssertionError("响应不是合法 JSON: " + json, e);
        }
    }
}
