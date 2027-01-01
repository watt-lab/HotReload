package lab.watt.hotreload.dev.mcp;

import com.sun.net.httpserver.HttpServer;
import lab.watt.hotreload.dev.HotReloadCtl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MCP server 测试：注入控制客户端或本地 HTTP 服务，验证 JSON-RPC 方法分发、工具路由、错误码与 stdio 行协议。
 */
class HotReloadMcpServerTest {

    @AfterEach
    void clearPortProperties() {
        System.clearProperty(HotReloadCtl.PORT_PROPERTY);
        System.clearProperty(HotReloadCtl.PORT_CONFIG_KEY);
        System.clearProperty(HotReloadCtl.TOKEN_PROPERTY);
    }

    private static final class RecordingClient implements HotReloadMcpServer.ControlClient {
        final List<String> calls = new ArrayList<>();
        final List<Integer> ports = new ArrayList<>();
        String body = "{\"ok\":true}";
        int statusCode = 200;
        Exception failure;

        @Override
        public HotReloadCtl.ControlResponse call(String action, int port) throws Exception {
            calls.add(action);
            ports.add(port);
            if (failure != null) {
                throw failure;
            }
            return new HotReloadCtl.ControlResponse(statusCode, body);
        }
    }

    private static class ExtendedRecordingClient implements HotReloadMcpServer.ControlClient {
        final List<String> calls = new ArrayList<>();
        String body = "{\"ok\":true}";
        int statusCode = 200;
        Exception failure;

        private HotReloadCtl.ControlResponse respond() throws Exception {
            if (failure != null) {
                throw failure;
            }
            return new HotReloadCtl.ControlResponse(statusCode, body);
        }

        @Override
        public HotReloadCtl.ControlResponse call(String action, int port) throws Exception {
            calls.add("action:" + action + ":" + port);
            return respond();
        }

        @Override
        public HotReloadCtl.ControlResponse push(String path, int port, String token) throws Exception {
            calls.add("push:" + path + ":" + port + ":" + token);
            return respond();
        }

        @Override
        public HotReloadCtl.ControlResponse invoke(String target, String method, List<String> args,
                                                   int port, String token) throws Exception {
            calls.add("invoke:" + target + ":" + method + ":" + args + ":" + port + ":" + token);
            return respond();
        }

        @Override
        public HotReloadCtl.ControlResponse groovy(String script, int port, String token) throws Exception {
            calls.add("groovy:" + script + ":" + port + ":" + token);
            return respond();
        }

        @Override
        public HotReloadCtl.ControlResponse sql(boolean clear, int port, String token) throws Exception {
            calls.add("sql:" + clear + ":" + port + ":" + token);
            return respond();
        }

        @Override
        public HotReloadCtl.ApplyResult apply(List<String> buildCommand, Path cwd, int port,
                                              String token, long timeoutMs, PrintStream err) throws Exception {
            calls.add("apply:" + buildCommand + ":" + cwd + ":" + port + ":" + token + ":" + timeoutMs);
            return new HotReloadCtl.ApplyResult(0, "hot-swap", "apply_method=hot-swap", "");
        }

        @Override
        public HotReloadCtl.ApplyResult wait(int port, String token, long timeoutMs) throws Exception {
            calls.add("wait:" + port + ":" + token + ":" + timeoutMs);
            return new HotReloadCtl.ApplyResult(0, "no-change", "apply_method=no-change", "");
        }

        @Override
        public HotReloadCtl.ControlResponse stale(int port, String token) throws Exception {
            calls.add("stale:" + port + ":" + token);
            return respond();
        }

        @Override
        public HotReloadCtl.ControlResponse diagnose(int port, String token) throws Exception {
            calls.add("diagnose:" + port + ":" + token);
            return respond();
        }

        @Override
        public HotReloadCtl.ControlResponse inspect(String className, Integer instanceId, String field,
                                                   int port, String token) throws Exception {
            calls.add("inspect:" + className + ":" + instanceId + ":" + field + ":" + port + ":" + token);
            return respond();
        }
    }

    private static HotReloadMcpServer server(RecordingClient client) {
        return new HotReloadMcpServer(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(),
                client, "9.9.9-test");
    }

    private static HotReloadMcpServer server(HotReloadMcpServer.ControlClient client) {
        return new HotReloadMcpServer(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream(),
                client, "9.9.9-test");
    }

    private static Map<String, Object> request(HotReloadMcpServer server, String line) {
        String response = server.handleLine(line);
        assertNotNull(response, "应返回响应");
        assertFalse(response.contains("\n"), "响应应为单行 JSON");
        return object(Json.parse(response));
    }

    @Test
    void initializeReturnsProtocolCapabilitiesAndServerInfo() {
        RecordingClient client = new RecordingClient();
        Map<String, Object> resp = request(server(client),
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":"
                        + "{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}");
        assertEquals("2.0", resp.get("jsonrpc"));
        assertEquals(1L, resp.get("id"));
        assertNull(resp.get("error"));
        Map<String, Object> result = object(resp.get("result"));
        assertEquals("2025-03-26", result.get("protocolVersion"));
        assertTrue(object(result.get("capabilities")).containsKey("tools"));
        Map<String, Object> serverInfo = object(result.get("serverInfo"));
        assertEquals("hotreload-mcp", serverInfo.get("name"));
        assertEquals("9.9.9-test", serverInfo.get("version"));
        assertTrue(client.calls.isEmpty());
    }

    @Test
    void initializeWithoutProtocolVersionFallsBackToDefault() {
        Map<String, Object> resp = request(server(new RecordingClient()),
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{}}");
        assertEquals(HotReloadMcpServer.PROTOCOL_VERSION,
                object(resp.get("result")).get("protocolVersion"));
    }

    @Test
    void initializedNotificationProducesNoResponse() {
        HotReloadMcpServer server = server(new RecordingClient());
        assertNull(server.handleLine("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));
        assertNull(server.handleLine("{\"jsonrpc\":\"2.0\",\"method\":\"unknown/notification\"}"));
    }

    @Test
    void pingReturnsEmptyResult() {
        Map<String, Object> resp = request(server(new RecordingClient()),
                "{\"jsonrpc\":\"2.0\",\"id\":\"p1\",\"method\":\"ping\"}");
        assertEquals("p1", resp.get("id"));
        assertTrue(object(resp.get("result")).isEmpty());
    }

    @Test
    void toolsListExposesLegacyAndNewToolsWithSchemas() {
        Map<String, Object> resp = request(server(new RecordingClient()),
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}");
        List<Object> tools = list(object(resp.get("result")).get("tools"));
        assertEquals(13, tools.size());
        List<String> names = new ArrayList<>();
        Map<String, Map<String, Object>> byName = new java.util.LinkedHashMap<>();
        for (Object item : tools) {
            Map<String, Object> tool = object(item);
            names.add((String) tool.get("name"));
            assertNotNull(tool.get("description"));
            Map<String, Object> schema = object(tool.get("inputSchema"));
            assertEquals("object", schema.get("type"));
            byName.put((String) tool.get("name"), tool);
        }
        assertEquals(List.of("hotreload_status", "hotreload_trigger", "hotreload_last_failure",
                "hotreload_push", "hotreload_invoke", "hotreload_groovy", "hotreload_sql",
                "hotreload_find_url", "hotreload_apply", "hotreload_wait",
                "hotreload_check_stale", "hotreload_diagnose", "hotreload_inspect"), names);

        for (String legacy : List.of("hotreload_status", "hotreload_trigger", "hotreload_last_failure")) {
            Map<String, Object> schema = object(byName.get(legacy).get("inputSchema"));
            Map<String, Object> portSchema = object(object(schema.get("properties")).get("port"));
            assertEquals("integer", portSchema.get("type"));
            assertFalse(schema.containsKey("required"), "port 应为可选参数");
        }

        Map<String, Object> pushSchema = object(byName.get("hotreload_push").get("inputSchema"));
        assertEquals(List.of("path"), pushSchema.get("required"));
        assertNotNull(object(pushSchema.get("properties")).get("token"));
        assertEquals("integer", object(object(pushSchema.get("properties")).get("port")).get("type"));

        Map<String, Object> invokeSchema = object(byName.get("hotreload_invoke").get("inputSchema"));
        Map<?, ?> invokeProps = object(invokeSchema.get("properties"));
        assertEquals("string", object(invokeProps.get("className")).get("type"));
        assertEquals("string", object(invokeProps.get("bean")).get("type"));
        assertEquals("string", object(invokeProps.get("method")).get("type"));
        assertEquals("array", object(invokeProps.get("args")).get("type"));
        assertEquals(List.of("method"), invokeSchema.get("required"));

        Map<String, Object> groovySchema = object(byName.get("hotreload_groovy").get("inputSchema"));
        assertEquals(List.of("script"), groovySchema.get("required"));

        Map<String, Object> sqlSchema = object(byName.get("hotreload_sql").get("inputSchema"));
        assertEquals("boolean", object(object(sqlSchema.get("properties")).get("clear")).get("type"));
        assertFalse(sqlSchema.containsKey("required"));

        Map<String, Object> findSchema = object(byName.get("hotreload_find_url").get("inputSchema"));
        Map<?, ?> findProps = object(findSchema.get("properties"));
        assertEquals("string", object(findProps.get("url")).get("type"));
        assertEquals("string", object(findProps.get("sourceDir")).get("type"));
        assertEquals(List.of("url"), findSchema.get("required"));
    }

    @Test
    void toolsCallInvokesControlClientWithResolvedPort() {
        int configured = HotReloadCtl.resolveConfiguredPort();
        RecordingClient client = new RecordingClient();
        client.body = "{\"triggered\":true}";
        HotReloadMcpServer server = server(client);

        Map<String, Object> statusResp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_status\",\"arguments\":{\"port\":19001}}}");
        assertCallResult(statusResp, false, "{\"triggered\":true}");

        request(server, "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"hotreload_trigger\",\"arguments\":{\"port\":\"19002\"}}}");
        request(server, "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"hotreload_last_failure\"}}");

        System.setProperty(HotReloadCtl.PORT_PROPERTY, "19003");
        request(server, "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"hotreload_last_failure\"}}");

        assertEquals(List.of("status", "trigger", "last-failure", "last-failure"), client.calls);
        assertEquals(List.of(19001, 19002, configured, 19003), client.ports);
    }

    @Test
    void toolsCallRoutesNewToolsToControlClient() {
        ExtendedRecordingClient client = new ExtendedRecordingClient();
        HotReloadMcpServer server = server((HotReloadMcpServer.ControlClient) client);

        Map<String, Object> pushResp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":20,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_push\",\"arguments\":"
                        + "{\"path\":\"target/classes\",\"port\":19011,\"token\":\"t1\"}}}");
        assertCallResult(pushResp, false, "{\"ok\":true}");

        Map<String, Object> invokeResp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":21,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_invoke\",\"arguments\":"
                        + "{\"className\":\"com.Foo\",\"method\":\"bar\",\"args\":[\"1\",\"x\"],"
                        + "\"port\":19012,\"token\":\"t2\"}}}");
        assertCallResult(invokeResp, false, "{\"ok\":true}");

        request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":22,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_invoke\",\"arguments\":"
                        + "{\"bean\":\"myBean\",\"method\":\"ping\",\"args\":[1,true],\"port\":19013}}}");

        request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":23,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_groovy\",\"arguments\":"
                        + "{\"script\":\"return 1+1\",\"port\":19014,\"token\":\"t3\"}}}");

        request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":24,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_sql\",\"arguments\":{\"port\":19015}}}");
        request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":25,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_sql\",\"arguments\":{\"clear\":true,\"port\":19016,\"token\":\"t4\"}}}");

        assertEquals(List.of(
                "push:target/classes:19011:t1",
                "invoke:com.Foo:bar:[1, x]:19012:t2",
                "invoke:@myBean:ping:[1, true]:19013:null",
                "groovy:return 1+1:19014:t3",
                "sql:false:19015:null",
                "sql:true:19016:t4"), client.calls);
    }

    @Test
    void toolsCallRoutesApplyAndWaitToControlClient() {
        ExtendedRecordingClient client = new ExtendedRecordingClient();
        HotReloadMcpServer server = server((HotReloadMcpServer.ControlClient) client);

        Map<String, Object> applyResp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":60,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_apply\",\"arguments\":"
                        + "{\"buildCommand\":[\"mvn\",\"compile\"],\"cwd\":\"/tmp\",\"timeoutMs\":5000,"
                        + "\"port\":19031,\"token\":\"ta\"}}}");
        assertCallResult(applyResp, false, "apply_method=hot-swap");
        Map<String, Object> applyResult = object(applyResp.get("result"));
        assertEquals("hot-swap", applyResult.get("applyMethod"));

        Map<String, Object> waitResp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":61,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_wait\",\"arguments\":"
                        + "{\"timeoutMs\":3000,\"port\":19032,\"token\":\"tw\"}}}");
        assertCallResult(waitResp, false, "apply_method=no-change");

        assertEquals(List.of(
                "apply:[mvn, compile]:" + Path.of("/tmp").toString() + ":19031:ta:5000",
                "wait:19032:tw:3000"), client.calls);
    }

    @Test
    void toolsCallNewToolNon2xxAndFailureBecomeToolError() {
        ExtendedRecordingClient client = new ExtendedRecordingClient();
        client.statusCode = 401;
        client.body = "{\"ok\":false,\"error\":\"unauthorized\"}";
        HotReloadMcpServer server = server((HotReloadMcpServer.ControlClient) client);
        Map<String, Object> unauthorized = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":30,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_groovy\",\"arguments\":{\"script\":\"x\",\"port\":19021}}}");
        assertCallResult(unauthorized, true, "{\"ok\":false,\"error\":\"unauthorized\"}");

        ExtendedRecordingClient failing = new ExtendedRecordingClient();
        failing.failure = new ConnectException("Connection refused");
        HotReloadMcpServer failingServer = server((HotReloadMcpServer.ControlClient) failing);
        Map<String, Object> failed = request(failingServer,
                "{\"jsonrpc\":\"2.0\",\"id\":31,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_sql\",\"arguments\":{\"port\":19022}}}");
        Map<String, Object> result = object(failed.get("result"));
        assertEquals(true, result.get("isError"));
        String text = (String) object(list(result.get("content")).get(0)).get("text");
        assertTrue(text.contains("19022"), text);
        assertTrue(text.contains("Connection refused"), text);
    }

    @Test
    void toolsCallNewToolInvalidArgumentsReturnInvalidParams() {
        ExtendedRecordingClient client = new ExtendedRecordingClient();
        HotReloadMcpServer server = server((HotReloadMcpServer.ControlClient) client);

        assertInvalidParams(server, "hotreload_push", "{}");
        assertInvalidParams(server, "hotreload_push", "{\"path\":123}");
        assertInvalidParams(server, "hotreload_push", "{\"path\":\"p\",\"port\":\"abc\"}");
        assertInvalidParams(server, "hotreload_invoke", "{\"method\":\"bar\"}");
        assertInvalidParams(server, "hotreload_invoke", "{\"className\":\"A\",\"method\":\"bar\",\"bean\":\"b\"}");
        assertInvalidParams(server, "hotreload_invoke", "{\"className\":\"A\"}");
        assertInvalidParams(server, "hotreload_invoke", "{\"className\":\"A\",\"method\":\"bar\",\"args\":\"x\"}");
        assertInvalidParams(server, "hotreload_invoke", "{\"className\":\"A\",\"method\":\"bar\",\"args\":[{}]}");
        assertInvalidParams(server, "hotreload_groovy", "{}");
        assertInvalidParams(server, "hotreload_groovy", "{\"script\":1}");
        assertInvalidParams(server, "hotreload_sql", "{\"clear\":\"maybe\"}");
        assertInvalidParams(server, "hotreload_find_url", "{}");
        assertInvalidParams(server, "hotreload_find_url", "{\"url\":123}");
        assertInvalidParams(server, "hotreload_push", "{\"path\":\"p\",\"token\":123}");
        assertTrue(client.calls.isEmpty(), "参数校验失败不应调用控制接口: " + client.calls);
    }

    private static void assertInvalidParams(HotReloadMcpServer server, String tool, String argumentsJson) {
        Map<String, Object> resp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":40,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"" + tool + "\",\"arguments\":" + argumentsJson + "}}");
        assertNull(resp.get("result"), "应返回 JSON-RPC error: " + resp);
        Map<String, Object> error = object(resp.get("error"));
        assertEquals(-32602L, ((Number) error.get("code")).longValue());
        assertTrue(String.valueOf(error.get("message")).startsWith("Invalid params: "), String.valueOf(error.get("message")));
    }

    @Test
    void toolsCallFindUrlReturnsMatches(@TempDir Path tempDir) throws IOException {
        Path srcDir = tempDir.resolve("src");
        Path controller = srcDir.resolve("demo/HelloController.java");
        Files.createDirectories(controller.getParent());
        String source = """
                package demo;

                @RestController
                public class HelloController {

                    @GetMapping("/hello/{name}")
                    public String hello() {
                        return "hi";
                    }
                }
                """;
        Files.writeString(controller, source, StandardCharsets.UTF_8);
        int helloLine = 0;
        String[] lines = source.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains("public String hello")) {
                helloLine = i + 1;
            }
        }
        HotReloadMcpServer server = server(new RecordingClient());
        String args = "{\"url\":\"/hello/world\",\"sourceDir\":\"" + escapeJson(srcDir.toString()) + "\"}";
        Map<String, Object> resp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":50,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_find_url\",\"arguments\":" + args + "}}");
        assertNull(resp.get("error"), String.valueOf(resp.get("error")));
        Map<String, Object> result = object(resp.get("result"));
        assertEquals(false, result.get("isError"));
        String text = (String) object(list(result.get("content")).get(0)).get("text");
        assertTrue(text.contains("/hello/{name} -> HelloController.java:" + helloLine
                + " HelloController#hello"), text);

        String missingArgs = "{\"url\":\"/not-found\",\"sourceDir\":\"" + escapeJson(srcDir.toString()) + "\"}";
        Map<String, Object> missing = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":51,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_find_url\",\"arguments\":" + missingArgs + "}}");
        Map<String, Object> missingResult = object(missing.get("result"));
        assertEquals(true, missingResult.get("isError"));
    }

    @Test
    void defaultClientCallsRealHttpEndpointForNewToolWithToken() throws Exception {
        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> requests = new CopyOnWriteArrayList<>();
        List<String> bodies = new CopyOnWriteArrayList<>();
        List<String> tokens = new CopyOnWriteArrayList<>();
        httpServer.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String token = exchange.getRequestHeaders().getFirst(HotReloadCtl.TOKEN_HEADER);
            tokens.add(token == null ? "" : token);
            byte[] body = "{\"ok\":true,\"result\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (var os = exchange.getResponseBody()) {
                os.write(body);
            } finally {
                exchange.close();
            }
        });
        httpServer.start();
        try {
            int port = httpServer.getAddress().getPort();
            String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                    + "{\"name\":\"hotreload_invoke\",\"arguments\":"
                    + "{\"className\":\"com.Foo\",\"method\":\"bar\",\"args\":[\"1\"],"
                    + "\"port\":" + port + ",\"token\":\"mcp-token\"}}}\n";
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            new HotReloadMcpServer(
                    new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out).run();
            String line = out.toString(StandardCharsets.UTF_8).trim();
            Map<String, Object> resp = object(Json.parse(line));
            assertCallResult(resp, false, "{\"ok\":true,\"result\":\"ok\"}");
            assertEquals(List.of("POST /invoke"), requests);
            assertEquals(List.of("mcp-token"), tokens);
            Map<String, Object> payload = object(Json.parse(bodies.get(0)));
            assertEquals("com.Foo", payload.get("className"));
            assertEquals("bar", payload.get("method"));
            assertEquals(List.of("1"), payload.get("args"));
        } finally {
            httpServer.stop(0);
        }
    }

    @Test
    void toolsCallReturnsIsErrorTextWhenConnectionFails() {
        RecordingClient client = new RecordingClient();
        client.failure = new ConnectException("Connection refused");
        Map<String, Object> resp = request(server(client),
                "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_status\",\"arguments\":{\"port\":19004}}}");
        Map<String, Object> result = object(resp.get("result"));
        assertEquals(true, result.get("isError"));
        Map<String, Object> content = object(list(result.get("content")).get(0));
        assertEquals("text", content.get("type"));
        String text = (String) content.get("text");
        assertTrue(text.contains("127.0.0.1:19004"), text);
        assertTrue(text.contains("Connection refused"), text);
        assertTrue(text.contains("hotreload.control-port"), text);
    }

    @Test
    void toolsCallMarksNon2xxResponseAsError() {
        RecordingClient client = new RecordingClient();
        client.statusCode = 500;
        client.body = "{\"error\":\"boom\"}";
        Map<String, Object> resp = request(server(client),
                "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_trigger\",\"arguments\":{\"port\":19005}}}");
        assertCallResult(resp, true, "{\"error\":\"boom\"}");
    }

    @Test
    void unknownToolReturnsInvalidParamsError() {
        Map<String, Object> resp = request(server(new RecordingClient()),
                "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\",\"params\":{\"name\":\"nope\"}}");
        Map<String, Object> error = object(resp.get("error"));
        assertEquals(-32602L, ((Number) error.get("code")).longValue());
        assertTrue(String.valueOf(error.get("message")).contains("nope"));
    }

    @Test
    void invalidPortArgumentReturnsInvalidParamsError() {
        RecordingClient client = new RecordingClient();
        Map<String, Object> resp = request(server(client),
                "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_status\",\"arguments\":{\"port\":\"abc\"}}}");
        assertEquals(-32602L, ((Number) object(resp.get("error")).get("code")).longValue());
        assertTrue(client.calls.isEmpty());
    }

    @Test
    void unknownMethodReturnsMethodNotFound() {
        Map<String, Object> resp = request(server(new RecordingClient()),
                "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"resources/list\"}");
        assertEquals(12L, resp.get("id"));
        Map<String, Object> error = object(resp.get("error"));
        assertEquals(-32601L, ((Number) error.get("code")).longValue());
        assertTrue(String.valueOf(error.get("message")).contains("resources/list"));
    }

    @Test
    void invalidJsonReturnsParseError() {
        String response = server(new RecordingClient()).handleLine("{not json");
        assertNotNull(response);
        Map<String, Object> resp = object(Json.parse(response));
        assertNull(resp.get("id"));
        Map<String, Object> error = object(resp.get("error"));
        assertEquals(-32700L, ((Number) error.get("code")).longValue());
    }

    @Test
    void nonObjectJsonReturnsInvalidRequest() {
        String response = server(new RecordingClient()).handleLine("[1,2,3]");
        assertNotNull(response);
        Map<String, Object> resp = object(Json.parse(response));
        assertNull(resp.get("id"));
        assertEquals(-32600L, ((Number) object(resp.get("error")).get("code")).longValue());
    }

    @Test
    void runReadsLinesUntilEofAndSkipsNotificationsAndBlankLines() {
        RecordingClient client = new RecordingClient();
        client.body = "{\"version\":\"1\"}";
        String input = String.join("\n",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
                "",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_status\",\"arguments\":{\"port\":19006}}}") + "\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HotReloadMcpServer server = new HotReloadMcpServer(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out, client, "1.0");
        server.run();

        List<String> responses = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\\R")) {
            if (!line.isEmpty()) {
                responses.add(line);
            }
        }
        assertEquals(3, responses.size(), out.toString(StandardCharsets.UTF_8));
        assertEquals(1L, object(Json.parse(responses.get(0))).get("id"));
        assertEquals(2L, object(Json.parse(responses.get(1))).get("id"));
        Map<String, Object> third = object(Json.parse(responses.get(2)));
        assertEquals(3L, third.get("id"));
        assertCallResult(third, false, "{\"version\":\"1\"}");
        assertEquals(List.of("status"), client.calls);
    }

    @Test
    void defaultClientCallsRealHttpControlEndpoint() throws Exception {
        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> requests = new ArrayList<>();
        httpServer.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            byte[] body = "{\"version\":\"abc\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (var os = exchange.getResponseBody()) {
                os.write(body);
            } finally {
                exchange.close();
            }
        });
        httpServer.start();
        try {
            int port = httpServer.getAddress().getPort();
            String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                    + "{\"name\":\"hotreload_status\",\"arguments\":{\"port\":" + port + "}}}\n";
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            new HotReloadMcpServer(
                    new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out).run();
            String line = out.toString(StandardCharsets.UTF_8).trim();
            Map<String, Object> resp = object(Json.parse(line));
            assertCallResult(resp, false, "{\"version\":\"abc\"}");
            assertEquals(List.of("GET /status"), requests);
        } finally {
            httpServer.stop(0);
        }
    }

    @Test
    void toolsCallRoutesEvidenceToolsToControlClient() {
        ExtendedRecordingClient client = new ExtendedRecordingClient();
        HotReloadMcpServer server = server((HotReloadMcpServer.ControlClient) client);

        Map<String, Object> staleResp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":70,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_check_stale\",\"arguments\":{\"port\":19041}}}");
        assertCallResult(staleResp, false, "{\"ok\":true}");

        Map<String, Object> diagnoseResp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":71,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_diagnose\",\"arguments\":{\"port\":19042,\"token\":\"td\"}}}");
        assertCallResult(diagnoseResp, false, "{\"ok\":true}");

        request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":72,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_inspect\",\"arguments\":"
                        + "{\"className\":\"com.Foo\",\"instanceId\":0,\"field\":\"name\",\"port\":19043,\"token\":\"ti\"}}}");

        assertEquals(List.of(
                "stale:19041:null",
                "diagnose:19042:td",
                "inspect:com.Foo:0:name:19043:ti"), client.calls);
    }

    @Test
    void readOnlyModeRejectsWriteToolsAndAllowsReadTools() {
        ExtendedRecordingClient client = new ExtendedRecordingClient();
        HotReloadMcpServer server = new HotReloadMcpServer(new ByteArrayInputStream(new byte[0]),
                new ByteArrayOutputStream(), (HotReloadMcpServer.ControlClient) client, "9.9.9-test", true);

        Map<String, Object> triggerResp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":80,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_trigger\",\"arguments\":{\"port\":19051}}}");
        assertEquals(true, object(triggerResp.get("result")).get("isError"));
        String text = (String) object(list(object(triggerResp.get("result")).get("content")).get(0)).get("text");
        assertTrue(text.contains("只读模式"), text);

        Map<String, Object> applyResp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":81,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_apply\",\"arguments\":{\"port\":19052}}}");
        assertEquals(true, object(applyResp.get("result")).get("isError"));

        Map<String, Object> sqlClearResp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":82,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_sql\",\"arguments\":{\"clear\":true,\"port\":19053}}}");
        assertEquals(true, object(sqlClearResp.get("result")).get("isError"));

        // 只读工具仍可用
        Map<String, Object> statusResp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":83,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_status\",\"arguments\":{\"port\":19054}}}");
        assertCallResult(statusResp, false, "{\"ok\":true}");

        Map<String, Object> staleResp = request(server,
                "{\"jsonrpc\":\"2.0\",\"id\":84,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"hotreload_check_stale\",\"arguments\":{\"port\":19055}}}");
        assertCallResult(staleResp, false, "{\"ok\":true}");

        // 写工具未被调用
        assertTrue(client.calls.stream().noneMatch(c -> c.startsWith("trigger") || c.startsWith("apply")
                || c.startsWith("sql:true")), client.calls.toString());
    }

    @Test
    void resolveReadOnlyDetectsFlagAndEnv() {
        assertFalse(HotReloadMcpServer.resolveReadOnly(new String[]{"status"}));
        assertTrue(HotReloadMcpServer.resolveReadOnly(new String[]{"--read-only"}));
        assertTrue(HotReloadMcpServer.resolveReadOnly(new String[]{"--readonly", "x"}));
        assertFalse(HotReloadMcpServer.resolveReadOnly(new String[]{}));
        assertFalse(HotReloadMcpServer.resolveReadOnly(null));
    }

    @Test
    void watchdogTimeoutReturnsToolError() throws Exception {
        ExtendedRecordingClient client = new ExtendedRecordingClient() {
            @Override
            public HotReloadCtl.ControlResponse stale(int port, String token) throws Exception {
                new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                return super.stale(port, token);
            }
        };
        HotReloadMcpServer server = server((HotReloadMcpServer.ControlClient) client);
        long prev = HotReloadMcpServer.DEFAULT_TOOL_TIMEOUT_MS;
        HotReloadMcpServer.DEFAULT_TOOL_TIMEOUT_MS = 200L;
        try {
            Map<String, Object> resp = request(server,
                    "{\"jsonrpc\":\"2.0\",\"id\":90,\"method\":\"tools/call\",\"params\":"
                            + "{\"name\":\"hotreload_check_stale\",\"arguments\":{\"port\":19061}}}");
            Map<String, Object> result = object(resp.get("result"));
            assertEquals(true, result.get("isError"));
            String text = (String) object(list(result.get("content")).get(0)).get("text");
            assertTrue(text.contains("19061"), text);
        } finally {
            HotReloadMcpServer.DEFAULT_TOOL_TIMEOUT_MS = prev;
        }
    }

    private static String escapeJson(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void assertCallResult(Map<String, Object> resp, boolean expectedError, String expectedText) {
        assertNull(resp.get("error"), "不应返回 JSON-RPC error: " + resp.get("error"));
        Map<String, Object> result = object(resp.get("result"));
        assertEquals(expectedError, result.get("isError"));
        List<Object> content = list(result.get("content"));
        assertEquals(1, content.size());
        Map<String, Object> first = object(content.get(0));
        assertEquals("text", first.get("type"));
        assertEquals(expectedText, first.get("text"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        assertTrue(value instanceof Map, "应为 JSON 对象: " + value);
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        assertTrue(value instanceof List, "应为 JSON 数组: " + value);
        return (List<Object>) value;
    }
}
