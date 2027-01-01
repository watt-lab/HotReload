package lab.watt.hotreload.dev;

import com.sun.net.httpserver.HttpServer;
import lab.watt.hotreload.dev.mcp.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 控制接口 CLI 测试：用本地 JDK HttpServer 验证请求方法/路径/JSON body/token 头、输出与退出码。
 */
class HotReloadCtlTest {

    private HttpServer server;
    private int port;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> tokens = new CopyOnWriteArrayList<>();
    private volatile int responseStatus = 200;
    private volatile String responseBody;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(exchange.getRequestMethod() + " " + path);
            bodies.add(requestBody);
            String token = exchange.getRequestHeaders().getFirst(HotReloadCtl.TOKEN_HEADER);
            tokens.add(token == null ? "" : token);
            String json = responseBody != null ? responseBody : "{\"path\":\"" + path + "\"}";
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(responseStatus, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        System.clearProperty(HotReloadCtl.PORT_PROPERTY);
        System.clearProperty(HotReloadCtl.PORT_CONFIG_KEY);
        System.clearProperty(HotReloadCtl.TOKEN_PROPERTY);
    }

    private record RunResult(int code, String out, String err) {
    }

    private static RunResult run(String... args) {
        return runWith(null, args);
    }

    private static RunResult runWith(HotReloadCtl.BuildRunner runner, String... args) {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        int code;
        try (PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
             PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8)) {
            code = runner == null
                    ? HotReloadCtl.run(args, out, err)
                    : HotReloadCtl.run(args, out, err, runner);
        }
        return new RunResult(code, outBytes.toString(StandardCharsets.UTF_8).trim(),
                errBytes.toString(StandardCharsets.UTF_8).trim());
    }

    private static Map<String, Object> object(Object value) {
        assertTrue(value instanceof Map, "应为 JSON 对象: " + value);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) value;
        return map;
    }

    private static List<?> list(Object value) {
        assertTrue(value instanceof List, "应为 JSON 数组: " + value);
        return (List<?>) value;
    }

    private HttpServer startStub(int status, String response, List<String> recordedRequests,
                                 List<String> recordedBodies) throws IOException {
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            recordedRequests.add(exchange.getRequestMethod() + " " + path);
            recordedBodies.add(requestBody);
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(status, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            } finally {
                exchange.close();
            }
        });
        stub.start();
        return stub;
    }

    @Test
    void statusSendsGetToStatusEndpointAndPrintsJson() {
        RunResult result = run("status", String.valueOf(port));
        assertEquals(0, result.code());
        assertEquals("{\"path\":\"/status\"}", result.out());
        assertTrue(result.err().isEmpty(), result.err());
        assertEquals(List.of("GET /status"), requests);
    }

    @Test
    void triggerSendsPostToTriggerEndpointAndPrintsJson() {
        RunResult result = run("trigger", String.valueOf(port));
        assertEquals(0, result.code());
        assertEquals("{\"path\":\"/trigger\"}", result.out());
        assertEquals(List.of("POST /trigger"), requests);
    }

    @Test
    void lastFailureSendsGetToLastFailureEndpointAndPrintsJson() {
        RunResult result = run("last-failure", String.valueOf(port));
        assertEquals(0, result.code());
        assertEquals("{\"path\":\"/last-failure\"}", result.out());
        assertEquals(List.of("GET /last-failure"), requests);
    }

    @Test
    void explicitPortArgumentOverridesConfiguredPort() {
        System.setProperty(HotReloadCtl.PORT_PROPERTY, "18001");
        RunResult result = run("status", String.valueOf(port));
        assertEquals(0, result.code());
        assertEquals(List.of("GET /status"), requests);
    }

    @Test
    void configuredPortPrefersSystemPropertiesOverDefault() {
        String env = System.getenv(HotReloadCtl.PORT_PROPERTY);
        int envPort = HotReloadCtl.DEFAULT_PORT;
        try {
            envPort = HotReloadCtl.parsePort(env);
        } catch (RuntimeException ignored) {
            // 环境变量未设置或非法：使用默认端口
        }

        System.setProperty(HotReloadCtl.PORT_PROPERTY, "18001");
        assertEquals(18001, HotReloadCtl.resolveConfiguredPort());
        System.setProperty(HotReloadCtl.PORT_CONFIG_KEY, "18002");
        assertEquals(18001, HotReloadCtl.resolveConfiguredPort());
        System.clearProperty(HotReloadCtl.PORT_PROPERTY);
        assertEquals(18002, HotReloadCtl.resolveConfiguredPort());
        System.clearProperty(HotReloadCtl.PORT_CONFIG_KEY);
        assertEquals(envPort, HotReloadCtl.resolveConfiguredPort());

        System.setProperty(HotReloadCtl.PORT_PROPERTY, "not-a-port");
        assertEquals(envPort, HotReloadCtl.resolveConfiguredPort());
    }

    @Test
    void parsePortRejectsInvalidValues() {
        assertEquals(12345, HotReloadCtl.parsePort(" 12345 "));
        assertThrows(IllegalArgumentException.class, () -> HotReloadCtl.parsePort("abc"));
        assertThrows(IllegalArgumentException.class, () -> HotReloadCtl.parsePort(""));
        assertThrows(IllegalArgumentException.class, () -> HotReloadCtl.parsePort("0"));
        assertThrows(IllegalArgumentException.class, () -> HotReloadCtl.parsePort("70000"));
    }

    @Test
    void connectionFailurePrintsClearErrorAndReturnsNonZero() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        RunResult result = run("status", String.valueOf(closedPort));
        assertEquals(1, result.code());
        assertTrue(result.out().isEmpty(), result.out());
        assertTrue(result.err().contains("cannot connect to HotReload control endpoint"), result.err());
        assertTrue(result.err().contains("127.0.0.1:" + closedPort), result.err());
        assertTrue(result.err().contains("hotreload.control-port"), result.err());
    }

    @Test
    void non2xxResponsePrintsErrorAndReturnsNonZero() {
        responseStatus = 405;
        RunResult result = run("trigger", String.valueOf(port));
        assertEquals(1, result.code());
        assertTrue(result.out().isEmpty(), result.out());
        assertTrue(result.err().contains("HTTP 405"), result.err());
        assertTrue(result.err().contains("\"path\":\"/trigger\""), result.err());
        assertEquals(List.of("POST /trigger"), requests);
    }

    @Test
    void invalidArgumentsReturnExitCode2() {
        RunResult unknown = run("nope", String.valueOf(port));
        assertEquals(2, unknown.code());
        assertTrue(unknown.err().contains("unknown command"), unknown.err());

        RunResult badPort = run("status", "abc");
        assertEquals(2, badPort.code());
        assertTrue(badPort.err().contains("invalid port"), badPort.err());

        RunResult tooMany = run("status", "17865", "extra");
        assertEquals(2, tooMany.code());
        assertTrue(tooMany.err().contains("too many arguments"), tooMany.err());

        RunResult noArgs = run();
        assertEquals(2, noArgs.code());
        assertTrue(noArgs.err().contains("Usage: hotreload-ctl"), noArgs.err());

        RunResult help = run("--help");
        assertEquals(0, help.code());
        assertTrue(help.out().contains("Usage: hotreload-ctl"), help.out());
    }

    @Test
    void newOptionErrorsReturnExitCode2() {
        RunResult missingPath = run("push");
        assertEquals(2, missingPath.code());
        assertTrue(missingPath.err().contains("missing required argument"), missingPath.err());

        RunResult badPort = run("push", "some-path", "--port", "abc");
        assertEquals(2, badPort.code());
        assertTrue(badPort.err().contains("invalid port"), badPort.err());

        RunResult badPorts = run("push", "some-path", "--ports", "1234,abc");
        assertEquals(2, badPorts.code());
        assertTrue(badPorts.err().contains("invalid port"), badPorts.err());

        RunResult missingValue = run("push", "some-path", "--port");
        assertEquals(2, missingValue.code());
        assertTrue(missingValue.err().contains("missing value"), missingValue.err());

        RunResult unknownOption = run("push", "some-path", "--bogus");
        assertEquals(2, unknownOption.code());
        assertTrue(unknownOption.err().contains("unknown option"), unknownOption.err());

        RunResult missingMethod = run("invoke", "com.example.Foo");
        assertEquals(2, missingMethod.code());
        assertTrue(missingMethod.err().contains("missing required arguments"), missingMethod.err());

        RunResult missingScript = run("groovy");
        assertEquals(2, missingScript.code());
        assertTrue(missingScript.err().contains("missing required argument"), missingScript.err());

        RunResult sqlTooMany = run("sql", "extra");
        assertEquals(2, sqlTooMany.code());
        assertTrue(sqlTooMany.err().contains("too many arguments"), sqlTooMany.err());

        RunResult missingUrl = run("find-url");
        assertEquals(2, missingUrl.code());
        assertTrue(missingUrl.err().contains("missing required argument"), missingUrl.err());
    }

    @Test
    void compileRunsDefaultBuildCommandThenTriggersAndPrintsStatus() {
        AtomicReference<List<String>> seenCommand = new AtomicReference<>();
        AtomicReference<Path> seenCwd = new AtomicReference<>();
        RunResult result = runWith((command, cwd, out, err) -> {
            seenCommand.set(command);
            seenCwd.set(cwd);
            return 0;
        }, "compile", String.valueOf(port));
        assertEquals(0, result.code(), result.err());
        assertEquals(List.of("mvn", "-q", "-DskipTests", "compile"), seenCommand.get());
        assertEquals(null, seenCwd.get());
        assertEquals(List.of("POST /trigger", "GET /status"), requests);
        assertEquals("{\"path\":\"/status\"}", result.out());
        assertTrue(result.err().isEmpty(), result.err());
    }

    @Test
    void compileUsesCustomCommandAndCwd(@TempDir Path tempDir) throws IOException {
        AtomicReference<List<String>> seenCommand = new AtomicReference<>();
        AtomicReference<Path> seenCwd = new AtomicReference<>();
        responseBody = "{\"ok\":true,\"status\":\"reloaded\"}";
        RunResult result = runWith((command, cwd, out, err) -> {
            seenCommand.set(command);
            seenCwd.set(cwd);
            return 0;
        }, "compile", String.valueOf(port), "--cwd", tempDir.toString(), "--", "custom-build", "-x", "--fast");
        assertEquals(0, result.code(), result.err());
        assertEquals(List.of("custom-build", "-x", "--fast"), seenCommand.get());
        assertEquals(tempDir.toAbsolutePath().normalize(), seenCwd.get());
        assertEquals(List.of("POST /trigger", "GET /status"), requests);
        assertEquals(responseBody, result.out());
    }

    @Test
    void compileBuildFailurePrintsExitCodeAndSkipsControlEndpoint() {
        RunResult result = runWith((command, cwd, out, err) -> 3, "compile", String.valueOf(port));
        assertEquals(1, result.code());
        assertTrue(result.out().isEmpty(), result.out());
        assertTrue(result.err().contains("build command failed with exit code 3"), result.err());
        assertTrue(requests.isEmpty(), requests.toString());
    }

    @Test
    void compileBuildRunnerIOExceptionReturnsOne() {
        RunResult result = runWith((command, cwd, out, err) -> {
            throw new IOException("mvn not found");
        }, "compile", String.valueOf(port));
        assertEquals(1, result.code());
        assertTrue(result.out().isEmpty(), result.out());
        assertTrue(result.err().contains("cannot run build command"), result.err());
        assertTrue(result.err().contains("mvn not found"), result.err());
        assertTrue(requests.isEmpty(), requests.toString());
    }

    @Test
    void compileMissingCwdReturnsOneWithoutRunningBuild(@TempDir Path tempDir) {
        AtomicInteger calls = new AtomicInteger();
        RunResult result = runWith((command, cwd, out, err) -> {
            calls.incrementAndGet();
            return 0;
        }, "compile", String.valueOf(port), "--cwd", tempDir.resolve("missing-dir").toString());
        assertEquals(1, result.code());
        assertEquals(0, calls.get());
        assertTrue(result.err().contains("working directory does not exist"), result.err());
        assertTrue(requests.isEmpty(), requests.toString());
    }

    @Test
    void compileConnectionFailureReturnsOne() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        RunResult result = runWith((command, cwd, out, err) -> 0, "compile", String.valueOf(closedPort));
        assertEquals(1, result.code());
        assertTrue(result.err().contains("cannot connect to HotReload control endpoint"), result.err());
        assertTrue(result.err().contains("127.0.0.1:" + closedPort + "/trigger"), result.err());
    }

    @Test
    void compileDefaultRunnerExecutesRealCommandAndCapturesOutput() {
        String javaBin = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java").toString();
        responseBody = "{\"ok\":true}";
        RunResult success = run("compile", String.valueOf(port), "--", javaBin, "-version");
        assertEquals(0, success.code(), success.err());
        assertEquals(responseBody, success.out());
        assertEquals(List.of("POST /trigger", "GET /status"), requests);
        assertTrue(success.err().toLowerCase().contains("version"), success.err());

        requests.clear();
        RunResult failure = run("compile", String.valueOf(port), "--", javaBin, "-invalid-option-xyz");
        assertEquals(1, failure.code());
        assertTrue(failure.out().isEmpty(), failure.out());
        assertTrue(failure.err().contains("build command failed with exit code"), failure.err());
        assertTrue(requests.isEmpty(), requests.toString());
    }

    @Test
    void compileArgumentValidationAndCommandBuilder() {        assertEquals(List.of("mvn", "-q", "-DskipTests", "compile"), HotReloadCtl.buildCompileCommand(List.of()));
        assertEquals(List.of("gradle", "compileJava"), HotReloadCtl.buildCompileCommand(List.of("gradle", "compileJava")));

        HotReloadCtl.BuildRunner noop = (command, cwd, out, err) -> 0;
        RunResult tooMany = runWith(noop, "compile", String.valueOf(port), "extra");
        assertEquals(2, tooMany.code());
        assertTrue(tooMany.err().contains("too many arguments"), tooMany.err());

        RunResult badPort = runWith(noop, "compile", "abc");
        assertEquals(2, badPort.code());
        assertTrue(badPort.err().contains("invalid port"), badPort.err());

        RunResult cwdOnStatus = runWith(noop, "status", String.valueOf(port), "--cwd", ".");
        assertEquals(2, cwdOnStatus.code());
        assertTrue(cwdOnStatus.err().contains("--cwd is only supported by compile"), cwdOnStatus.err());

        RunResult argsOnStatus = runWith(noop, "status", String.valueOf(port), "--args", "[]");
        assertEquals(2, argsOnStatus.code());
        assertTrue(argsOnStatus.err().contains("--args is only supported by invoke"), argsOnStatus.err());
    }

    @Test
    void invokeArgsJsonPreservesTypesAndUsesPositionalPort() {
        RunResult result = run("invoke", "@myBean", "ping", String.valueOf(port),
                "--args", "[\"x\", 5, true, null]");
        assertEquals(0, result.code(), result.err());
        assertEquals(List.of("POST /invoke"), requests);
        Map<String, Object> payload = object(Json.parse(bodies.get(0)));
        assertEquals("myBean", payload.get("bean"));
        assertEquals("ping", payload.get("method"));
        assertEquals(java.util.Arrays.asList("x", 5L, true, null), payload.get("args"));

        requests.clear();
        bodies.clear();
        RunResult withOptionPort = run("invoke", "@myBean", "ping", "--args=[1,2]",
                "--port", String.valueOf(port));
        assertEquals(0, withOptionPort.code(), withOptionPort.err());
        Map<String, Object> optionPayload = object(Json.parse(bodies.get(0)));
        assertEquals(List.of(1L, 2L), optionPayload.get("args"));

        RunResult notArray = run("invoke", "@myBean", "ping", "--args", "{\"a\":1}",
                "--port", String.valueOf(port));
        assertEquals(2, notArray.code());
        assertTrue(notArray.err().contains("--args must be a JSON array"), notArray.err());

        RunResult badJson = run("invoke", "@myBean", "ping", "--args", "[bad",
                "--port", String.valueOf(port));
        assertEquals(2, badJson.code());
        assertTrue(badJson.err().contains("invalid --args JSON"), badJson.err());

        RunResult tooMany = run("invoke", "@myBean", "ping", String.valueOf(port), "extra",
                "--args", "[]");
        assertEquals(2, tooMany.code());
        assertTrue(tooMany.err().contains("too many arguments"), tooMany.err());
    }

    @Test
    void pushSingleClassFileEncodesPayload(@TempDir Path tempDir) throws IOException {
        Path classFile = tempDir.resolve("target/classes/com/example/Foo.class");
        Files.createDirectories(classFile.getParent());
        byte[] bytes = new byte[]{1, 2, 3, 7, 9};
        Files.write(classFile, bytes);
        responseBody = "{\"ok\":true,\"classes\":[\"com.example.Foo\"],\"resources\":[],\"triggered\":true}";

        RunResult result = run("push", classFile.toString(), "--port", String.valueOf(port));
        assertEquals(0, result.code(), result.err());
        assertEquals(responseBody, result.out());
        assertEquals(List.of("POST /reload"), requests);

        Map<String, Object> payload = object(Json.parse(bodies.get(0)));
        List<?> classes = list(payload.get("classes"));
        assertEquals(1, classes.size());
        Map<String, Object> entry = object(classes.get(0));
        assertEquals("com.example.Foo", entry.get("name"));
        assertEquals(Base64.getEncoder().encodeToString(bytes), entry.get("bytes"));
        assertTrue(list(payload.get("resources")).isEmpty());
    }

    @Test
    void pushDirectoryCollectsClassesAndResources(@TempDir Path tempDir) throws IOException {
        Path classFile = tempDir.resolve("target/classes/com/example/Foo.class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, new byte[]{4, 5});
        Path resource = tempDir.resolve("mapper/UserMapper.xml");
        Files.createDirectories(resource.getParent());
        String xml = "<mapper><select id=\"find\"/></mapper>";
        Files.writeString(resource, xml, StandardCharsets.UTF_8);

        RunResult result = run("push", tempDir.toString(), "--port", String.valueOf(port));
        assertEquals(0, result.code(), result.err());
        assertEquals(List.of("POST /reload"), requests);

        Map<String, Object> payload = object(Json.parse(bodies.get(0)));
        List<?> classes = list(payload.get("classes"));
        assertEquals(1, classes.size());
        assertEquals("com.example.Foo", object(classes.get(0)).get("name"));
        List<?> resources = list(payload.get("resources"));
        assertEquals(1, resources.size());
        Map<String, Object> res = object(resources.get(0));
        assertEquals("mapper/UserMapper.xml", res.get("path"));
        assertEquals(Base64.getEncoder().encodeToString(xml.getBytes(StandardCharsets.UTF_8)), res.get("bytes"));
    }

    @Test
    void pushClassFallsBackToDirectoryRelativeName(@TempDir Path tempDir) throws IOException {
        Path root = tempDir.resolve("out-dir");
        Path classFile = root.resolve("com/example/Bar.class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, new byte[]{8});

        RunResult result = run("push", root.toString(), "--port", String.valueOf(port));
        assertEquals(0, result.code(), result.err());
        Map<String, Object> payload = object(Json.parse(bodies.get(0)));
        List<?> classes = list(payload.get("classes"));
        assertEquals("com.example.Bar", object(classes.get(0)).get("name"));
    }

    @Test
    void pushSingleResourceUsesFileName(@TempDir Path tempDir) throws IOException {
        Path resource = tempDir.resolve("application.properties");
        String content = "server.port=8080\n";
        Files.writeString(resource, content, StandardCharsets.UTF_8);

        RunResult result = run("push", resource.toString(), "--port", String.valueOf(port));
        assertEquals(0, result.code(), result.err());
        Map<String, Object> payload = object(Json.parse(bodies.get(0)));
        assertTrue(list(payload.get("classes")).isEmpty());
        List<?> resources = list(payload.get("resources"));
        assertEquals(1, resources.size());
        assertEquals("application.properties", object(resources.get(0)).get("path"));
    }

    @Test
    void pushMissingPathReturnsOne(@TempDir Path tempDir) {
        RunResult result = run("push", tempDir.resolve("missing-dir").toString(),
                "--port", String.valueOf(port));
        assertEquals(1, result.code());
        assertTrue(result.out().isEmpty(), result.out());
        assertTrue(result.err().contains("cannot read push path"), result.err());
        assertTrue(requests.isEmpty());
    }

    @Test
    void pushBroadcastsSamePayloadToAllPorts(@TempDir Path tempDir) throws IOException {
        Path classFile = tempDir.resolve("com/example/Foo.class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, new byte[]{1});
        List<String> req1 = new CopyOnWriteArrayList<>();
        List<String> body1 = new CopyOnWriteArrayList<>();
        List<String> req2 = new CopyOnWriteArrayList<>();
        List<String> body2 = new CopyOnWriteArrayList<>();
        HttpServer server1 = startStub(200, "{\"port\":1,\"ok\":true}", req1, body1);
        HttpServer server2 = startStub(200, "{\"port\":2,\"ok\":true}", req2, body2);
        try {
            int p1 = server1.getAddress().getPort();
            int p2 = server2.getAddress().getPort();
            RunResult result = run("push", tempDir.toString(), "--ports", p1 + "," + p2);
            assertEquals(0, result.code(), result.err());
            assertEquals(List.of("POST /reload"), req1);
            assertEquals(List.of("POST /reload"), req2);
            assertEquals(body1.get(0), body2.get(0));
            assertTrue(result.out().contains("[" + p1 + "] "), result.out());
            assertTrue(result.out().contains("[" + p2 + "] "), result.out());
            assertTrue(result.out().contains("\"port\":1"), result.out());
            assertTrue(result.out().contains("\"port\":2"), result.out());
        } finally {
            server1.stop(0);
            server2.stop(0);
        }
    }

    @Test
    void pushBroadcastReturnsOneWhenAnyPortFails(@TempDir Path tempDir) throws IOException {
        Path classFile = tempDir.resolve("com/example/Foo.class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, new byte[]{1});
        List<String> req1 = new CopyOnWriteArrayList<>();
        List<String> body1 = new CopyOnWriteArrayList<>();
        List<String> req2 = new CopyOnWriteArrayList<>();
        List<String> body2 = new CopyOnWriteArrayList<>();
        HttpServer server1 = startStub(200, "{\"ok\":true}", req1, body1);
        HttpServer server2 = startStub(500, "{\"ok\":false,\"error\":\"boom\"}", req2, body2);
        try {
            int p1 = server1.getAddress().getPort();
            int p2 = server2.getAddress().getPort();
            RunResult conflict = run("push", tempDir.toString(), "--port", String.valueOf(p1),
                    "--ports", p1 + "," + p2);
            assertEquals(2, conflict.code());
            assertTrue(conflict.err().contains("cannot use both --port and --ports"), conflict.err());

            RunResult result = run("push", tempDir.toString(), "--ports", p1 + "," + p2);
            assertEquals(1, result.code());
            assertEquals(List.of("POST /reload"), req1);
            assertEquals(List.of("POST /reload"), req2);
            assertTrue(result.out().contains("[" + p1 + "] "), result.out());
            assertTrue(result.err().contains("port " + p2), result.err());
            assertTrue(result.err().contains("HTTP 500"), result.err());
            assertTrue(result.err().contains("boom"), result.err());
        } finally {
            server1.stop(0);
            server2.stop(0);
        }
    }

    @Test
    void invokeSendsClassOrBeanPayload(@TempDir Path tempDir) {
        RunResult classResult = run("invoke", "com.example.Foo", "bar", "1", "x",
                "--port", String.valueOf(port), "--token", "secret");
        assertEquals(0, classResult.code(), classResult.err());
        assertEquals(List.of("POST /invoke"), requests);
        assertEquals(List.of("secret"), tokens);
        Map<String, Object> payload = object(Json.parse(bodies.get(0)));
        assertEquals("com.example.Foo", payload.get("className"));
        assertEquals("bar", payload.get("method"));
        assertEquals(List.of("1", "x"), payload.get("args"));

        requests.clear();
        bodies.clear();
        tokens.clear();
        System.setProperty(HotReloadCtl.TOKEN_PROPERTY, "env-token");
        RunResult beanResult = run("invoke", "@myBean", "ping", "--port", String.valueOf(port));
        assertEquals(0, beanResult.code(), beanResult.err());
        Map<String, Object> beanPayload = object(Json.parse(bodies.get(0)));
        assertEquals("myBean", beanPayload.get("bean"));
        assertTrue(!beanPayload.containsKey("className"));
        assertEquals("ping", beanPayload.get("method"));
        assertEquals(List.of(), beanPayload.get("args"));
        assertEquals(List.of("env-token"), tokens);
    }

    @Test
    void groovySendsScriptPayload() {
        responseBody = "{\"ok\":true,\"result\":\"2\"}";
        RunResult result = run("groovy", "return 1 + 1", "--port", String.valueOf(port), "--token", "cli-token");
        assertEquals(0, result.code(), result.err());
        assertEquals(responseBody, result.out());
        assertEquals(List.of("POST /groovy"), requests);
        Map<String, Object> payload = object(Json.parse(bodies.get(0)));
        assertEquals("return 1 + 1", payload.get("script"));
        assertEquals(List.of("cli-token"), tokens);
    }

    @Test
    void sqlSendsGetOrClearPost() {
        responseBody = "{\"ok\":true,\"capacity\":200,\"records\":[]}";
        RunResult listResult = run("sql", "--port", String.valueOf(port));
        assertEquals(0, listResult.code(), listResult.err());
        assertEquals(responseBody, listResult.out());

        responseBody = "{\"ok\":true}";
        RunResult clearResult = run("sql", "--port", String.valueOf(port), "--clear");
        assertEquals(0, clearResult.code(), clearResult.err());
        assertEquals(List.of("GET /sql", "POST /sql/clear"), requests);
    }

    @Test
    void newCommandNon2xxReturnsOneAndPrintsError() {
        responseStatus = 401;
        responseBody = "{\"ok\":false,\"error\":\"unauthorized\"}";
        RunResult result = run("invoke", "com.example.Foo", "bar", "--port", String.valueOf(port));
        assertEquals(1, result.code());
        assertTrue(result.out().isEmpty(), result.out());
        assertTrue(result.err().contains("HTTP 401"), result.err());
        assertTrue(result.err().contains("unauthorized"), result.err());
    }

    @Test
    void tokenFromSystemPropertyIsSentByStatus(@TempDir Path tempDir) {
        System.setProperty(HotReloadCtl.TOKEN_PROPERTY, "prop-token");
        responseStatus = 401;
        RunResult result = run("status", String.valueOf(port));
        assertEquals(1, result.code());
        assertEquals(List.of("prop-token"), tokens);
    }

    @Test
    void findUrlMatchesSpringAndJaxrsRoutes(@TempDir Path tempDir) throws IOException {
        Path srcDir = tempDir.resolve("src");
        Path controller = srcDir.resolve("demo/UserController.java");
        Files.createDirectories(controller.getParent());
        String controllerSource = """
                package demo;

                import org.springframework.web.bind.annotation.*;

                @RestController
                @RequestMapping("/api")
                public class UserController {

                    // @GetMapping("/ignored-in-comment")
                    @GetMapping("/users/{id}")
                    public User getUser() {
                        return null;
                    }

                    @RequestMapping(value = {"/users", "/users/all"}, method = RequestMethod.GET)
                    public List<User> list() {
                        return null;
                    }
                }
                """;
        Files.writeString(controller, controllerSource, StandardCharsets.UTF_8);
        Path resource = srcDir.resolve("demo/OrderResource.java");
        String resourceSource = """
                package demo;

                import javax.ws.rs.*;

                @Path("/orders")
                public class OrderResource {

                    @GET
                    @Path("/{id}")
                    public Order get() {
                        return null;
                    }

                    @POST
                    public void create() {
                    }
                }
                """;
        Files.writeString(resource, resourceSource, StandardCharsets.UTF_8);

        int getUserLine = lineOf(controllerSource, "public User getUser");
        int listLine = lineOf(controllerSource, "public List<User> list");
        int orderGetLine = lineOf(resourceSource, "public Order get");

        RunResult variable = run("find-url", "/api/users/42", srcDir.toString());
        assertEquals(0, variable.code(), variable.err());
        assertTrue(variable.out().contains("/api/users/{id} -> UserController.java:"
                + getUserLine + " UserController#getUser"), variable.out());

        RunResult query = run("find-url", "/api/users?page=1&size=10", srcDir.toString());
        assertEquals(0, query.code(), query.err());
        assertTrue(query.out().contains("/api/users -> UserController.java:"
                + listLine + " UserController#list"), query.out());

        RunResult jaxrs = run("find-url", "/orders/99", srcDir.toString());
        assertEquals(0, jaxrs.code(), jaxrs.err());
        assertTrue(jaxrs.out().contains("/orders/{id} -> OrderResource.java:"
                + orderGetLine + " OrderResource#get"), jaxrs.out());

        RunResult none = run("find-url", "/api/nope", srcDir.toString());
        assertEquals(1, none.code());
        assertTrue(none.out().isEmpty(), none.out());
        assertTrue(none.err().contains("no controller method matches"), none.err());
    }

    @Test
    void applyRunsBuildTriggersAndAwaitsReload() {
        AtomicReference<List<String>> seenCommand = new AtomicReference<>();
        responseBody = "{\"completed\":true,\"generation\":1,\"applied\":2,\"skipped\":0,\"rejected\":0,\"failed\":0,\"restartRequested\":false,\"reason\":\"\"}";
        RunResult result = runWith((command, cwd, out, err) -> {
            seenCommand.set(command);
            return 0;
        }, "apply", String.valueOf(port));
        assertEquals(0, result.code(), result.err());
        assertEquals(List.of("mvn", "-q", "-DskipTests", "compile"), seenCommand.get());
        assertEquals("apply_method=hot-swap", result.out());
        assertEquals(List.of("GET /status", "POST /trigger", "POST /await"), requests);
    }

    @Test
    void applyWithCustomCommandAndCwd(@TempDir Path tempDir) {
        responseBody = "{\"completed\":true,\"generation\":1,\"applied\":0,\"skipped\":1,\"rejected\":0,\"failed\":0,\"restartRequested\":false,\"reason\":\"\"}";
        RunResult result = runWith((command, cwd, out, err) -> 0, "apply",
                String.valueOf(port), "--cwd", tempDir.toString(), "--", "gradle", "compileJava");
        assertEquals(0, result.code(), result.err());
        assertEquals("apply_method=no-change", result.out());
        assertEquals(List.of("GET /status", "POST /trigger", "POST /await"), requests);
    }

    @Test
    void applyOutputJsonWhenRequested() {
        responseBody = "{\"completed\":true,\"generation\":1,\"applied\":1,\"skipped\":0,\"rejected\":0,\"failed\":0,\"restartRequested\":false,\"reason\":\"\"}";
        RunResult result = runWith((command, cwd, out, err) -> 0, "apply", String.valueOf(port), "--json");
        assertEquals(0, result.code(), result.err());
        assertTrue(result.out().contains("\"apply_method\":\"hot-swap\""), result.out());
        assertTrue(result.out().contains("\"exit_code\":0"), result.out());
    }

    @Test
    void applyCompileFailureReturnsExitOne() {
        RunResult result = runWith((command, cwd, out, err) -> 1, "apply", String.valueOf(port));
        assertEquals(1, result.code());
        assertTrue(result.out().isEmpty(), result.out());
        assertTrue(result.err().contains("build command failed with exit code 1"), result.err());
        assertTrue(requests.isEmpty(), requests.toString());
    }

    @Test
    void applyRefusedReturnsExitTwo() {
        responseBody = "{\"completed\":true,\"generation\":1,\"applied\":0,\"skipped\":0,\"rejected\":1,\"failed\":1,\"restartRequested\":false,\"reason\":\"needs restart\"}";
        RunResult result = runWith((command, cwd, out, err) -> 0, "apply", String.valueOf(port));
        assertEquals(2, result.code(), result.err());
        assertTrue(result.out().contains("apply_method=refused"), result.out());
        assertTrue(result.out().contains("needs restart"), result.out());
    }

    @Test
    void applyFastRestartReturnsExitZero() {
        responseBody = "{\"completed\":true,\"generation\":1,\"applied\":0,\"skipped\":0,\"rejected\":1,\"failed\":1,\"restartRequested\":true,\"reason\":\"needs restart\"}";
        RunResult result = runWith((command, cwd, out, err) -> 0, "apply", String.valueOf(port));
        assertEquals(0, result.code(), result.err());
        assertTrue(result.out().contains("apply_method=fast-restart"), result.out());
    }

    @Test
    void applyTimeoutReturnsExitThree() {
        responseBody = "{\"completed\":false,\"generation\":0,\"applied\":0,\"skipped\":0,\"rejected\":0,\"failed\":0,\"restartRequested\":false,\"reason\":\"\"}";
        RunResult result = runWith((command, cwd, out, err) -> 0, "apply", String.valueOf(port));
        assertEquals(3, result.code(), result.err());
        assertTrue(result.out().contains("apply_method=timeout"), result.out());
    }

    @Test
    void waitTriggersAndAwaitsReload() {
        responseBody = "{\"completed\":true,\"generation\":1,\"applied\":1,\"skipped\":0,\"rejected\":0,\"failed\":0,\"restartRequested\":false,\"reason\":\"\"}";
        RunResult result = run("wait", String.valueOf(port));
        assertEquals(0, result.code(), result.err());
        assertEquals("apply_method=hot-swap", result.out());
        assertEquals(List.of("GET /status", "POST /trigger", "POST /await"), requests);
    }

    @Test
    void waitJsonOutput() {
        responseBody = "{\"completed\":true,\"generation\":1,\"applied\":0,\"skipped\":1,\"rejected\":0,\"failed\":0,\"restartRequested\":false,\"reason\":\"\"}";
        RunResult result = run("wait", String.valueOf(port), "--json");
        assertEquals(0, result.code(), result.err());
        assertTrue(result.out().contains("\"apply_method\":\"no-change\""), result.out());
    }

    @Test
    void compileWaitFlagBehavesLikeApply() {
        responseBody = "{\"completed\":true,\"generation\":1,\"applied\":1,\"skipped\":0,\"rejected\":0,\"failed\":0,\"restartRequested\":false,\"reason\":\"\"}";
        RunResult result = runWith((command, cwd, out, err) -> 0, "compile", String.valueOf(port), "--wait");
        assertEquals(0, result.code(), result.err());
        assertTrue(result.out().contains("apply_method=hot-swap"), result.out());
        assertEquals(List.of("GET /status", "POST /trigger", "POST /await"), requests);
    }

    @Test
    void applyAndWaitRejectInvalidOptions() {
        RunResult badTimeout = runWith((command, cwd, out, err) -> 0, "apply", String.valueOf(port), "--timeout", "abc");
        assertEquals(2, badTimeout.code());
        assertTrue(badTimeout.err().contains("invalid --timeout"), badTimeout.err());

        RunResult waitOnStatus = runWith((command, cwd, out, err) -> 0, "status", String.valueOf(port), "--wait");
        assertEquals(2, waitOnStatus.code());
        assertTrue(waitOnStatus.err().contains("--wait is only supported"), waitOnStatus.err());
    }

    @Test
    void setupWritesSkillAndMcpConfig(@TempDir Path tempDir) throws IOException {
        Path dummyJar = tempDir.resolve("hotreload-dev-0.3.0-SNAPSHOT.jar");
        Files.writeString(dummyJar, "dummy", StandardCharsets.UTF_8);

        RunResult result = run("setup", "--project", tempDir.toString(), "--jar", dummyJar.toString());
        assertEquals(0, result.code(), result.err());

        Path claudeSkill = tempDir.resolve(".claude/skills/hotreload/SKILL.md");
        Path agentsSkill = tempDir.resolve(".agents/skills/hotreload/SKILL.md");
        assertTrue(Files.isRegularFile(claudeSkill), "claude skill 应写入");
        assertTrue(Files.isRegularFile(agentsSkill), "agents skill 应写入");
        String skill = Files.readString(claudeSkill, StandardCharsets.UTF_8);
        assertTrue(skill.contains("name: hotreload"), skill);
        assertTrue(skill.contains("apply_method"), skill);
        assertEquals(skill, Files.readString(agentsSkill, StandardCharsets.UTF_8));

        Map<String, Object> mcp = object(Json.parse(Files.readString(
                tempDir.resolve(".mcp.json"), StandardCharsets.UTF_8)));
        Map<?, ?> servers = object(mcp.get("mcpServers"));
        Map<?, ?> hotreload = object(servers.get("hotreload"));
        assertEquals("java", hotreload.get("command"));
        List<?> args = list(hotreload.get("args"));
        assertEquals(dummyJar.toString(), args.get(1));
        assertEquals("lab.watt.hotreload.dev.mcp.HotReloadMcpServer", args.get(2));

        Map<String, Object> cursor = object(Json.parse(Files.readString(
                tempDir.resolve(".cursor/mcp.json"), StandardCharsets.UTF_8)));
        assertEquals("java", object(object(cursor.get("mcpServers")).get("hotreload")).get("command"));
    }

    @Test
    void setupIsIdempotentAndPreservesExistingServers(@TempDir Path tempDir) throws IOException {
        Path dummyJar = tempDir.resolve("hotreload-dev.jar");
        Files.writeString(dummyJar, "dummy", StandardCharsets.UTF_8);

        Path mcpFile = tempDir.resolve(".mcp.json");
        Files.writeString(mcpFile, """
                {"mcpServers":{"other":{"command":"node","args":["x"]}},"保留字段":42}
                """, StandardCharsets.UTF_8);

        RunResult first = run("setup", "--project", tempDir.toString(), "--jar", dummyJar.toString());
        assertEquals(0, first.code(), first.err());
        RunResult second = run("setup", "--project", tempDir.toString(), "--jar", dummyJar.toString());
        assertEquals(0, second.code(), second.err());

        Map<String, Object> mcp = object(Json.parse(Files.readString(mcpFile, StandardCharsets.UTF_8)));
        Map<?, ?> servers = object(mcp.get("mcpServers"));
        assertTrue(servers.containsKey("other"), "已有其它 server 应保留");
        assertEquals(42L, ((Number) mcp.get("保留字段")).longValue(), "已有顶层字段应保留");
        assertTrue(servers.containsKey("hotreload"), "hotreload server 应存在");
    }

    @Test
    void setupGlobalPrintsCommands(@TempDir Path tempDir) throws IOException {
        Path dummyJar = tempDir.resolve("hotreload-dev.jar");
        Files.writeString(dummyJar, "dummy", StandardCharsets.UTF_8);

        RunResult result = run("setup", "--global", "--jar", dummyJar.toString());
        assertEquals(0, result.code(), result.err());
        assertTrue(result.out().contains("claude mcp add hotreload"), result.out());
        assertTrue(result.out().contains("codex mcp add hotreload"), result.out());
        assertTrue(result.out().contains("Cursor"), result.out());
        assertTrue(result.out().contains(dummyJar.toString()), result.out());
    }

    @Test
    void setupMissingJarReturnsOne(@TempDir Path tempDir) {
        RunResult result = run("setup", "--project", tempDir.toString());
        assertEquals(1, result.code());
        assertTrue(result.err().contains("cannot locate hotreload-dev jar"), result.err());
    }

    @Test
    void setupRejectsExtraArguments(@TempDir Path tempDir) {
        RunResult result = run("setup", tempDir.toString(), "extra");
        assertEquals(2, result.code());
        assertTrue(result.err().contains("too many arguments"), result.err());
    }

    private static int lineOf(String source, String needle) {
        String[] lines = source.split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains(needle)) {
                return i + 1;
            }
        }
        throw new AssertionError("line not found for: " + needle);
    }
}
