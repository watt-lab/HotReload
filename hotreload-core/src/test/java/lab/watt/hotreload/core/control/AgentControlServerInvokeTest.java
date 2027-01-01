package lab.watt.hotreload.core.control;

import lab.watt.hotreload.core.debug.DebugToolkit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * POST /invoke Spring Bean 调用测试：bean 名 / 类型全名 / 类型简单名解析、JSON 参数类型转换、
 * 找不到 Bean/方法、方法异常隔离、非法 JSON 与 405。
 */
class AgentControlServerInvokeTest {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    private static final String REGISTRY_SOURCE = String.join("\n",
            "package lab.watt.hotreload.plugin.spring;",
            "import java.util.LinkedHashMap;",
            "import java.util.List;",
            "import java.util.Map;",
            "public class SpringContextRegistry {",
            "    public static List<Object> getActiveContexts() {",
            "        return List.of(new Ctx());",
            "    }",
            "    public static class Ctx {",
            "        public Object getBean(String name) {",
            "            if (\"greeterBean\".equals(name)) return new lab.watt.hotreload.stub.Greeter();",
            "            throw new IllegalStateException(\"No bean named '\" + name + \"' available\");",
            "        }",
            "        public Map<String, Object> getBeansOfType(Class<?> type) {",
            "            if (type != null && \"lab.watt.hotreload.stub.Greeter\".equals(type.getName())) {",
            "                Map<String, Object> map = new LinkedHashMap<>();",
            "                map.put(\"greeterBean\", new lab.watt.hotreload.stub.Greeter());",
            "                return map;",
            "            }",
            "            return Map.of();",
            "        }",
            "        public String[] getBeanDefinitionNames() {",
            "            return new String[]{\"greeterBean\"};",
            "        }",
            "        public Class<?> getType(String name) {",
            "            if (\"greeterBean\".equals(name)) return lab.watt.hotreload.stub.Greeter.class;",
            "            return null;",
            "        }",
            "    }",
            "}");

    private static final String GREETER_SOURCE = String.join("\n",
            "package lab.watt.hotreload.stub;",
            "public class Greeter {",
            "    public String hi(String name) { return \"bean-hi \" + name; }",
            "    public String describe(String text, int count, boolean flag) {",
            "        return text + \":\" + count + \":\" + flag;",
            "    }",
            "    public String nullable(String value) {",
            "        return value == null ? \"was-null\" : \"value:\" + value;",
            "    }",
            "    public String fail() { throw new IllegalStateException(\"bean boom\"); }",
            "}");

    @TempDir
    Path tempDir;

    @Test
    void invokeBeanByNameAndTypeSupportsJsonArgTypes() throws Exception {
        Path classes = compileStub();
        try (URLClassLoader loader = new URLClassLoader(new URL[]{classes.toUri().toURL()},
                AgentControlServerInvokeTest.class.getClassLoader())) {
            ClassLoader previous = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(loader);
            try (AgentControlServer server = startServer()) {
                int port = server.port();

                Map<String, Object> byName = object(parse(sendRaw(port, "POST", "/invoke",
                        "{\"bean\":\"greeterBean\",\"method\":\"hi\",\"args\":[\"neo\"]}").body()));
                assertEquals(true, byName.get("ok"));
                assertEquals("bean-hi neo", byName.get("result"));
                assertEquals("java.lang.String", byName.get("resultType"));

                Map<String, Object> byFullType = object(parse(sendRaw(port, "POST", "/invoke",
                        "{\"bean\":\"lab.watt.hotreload.stub.Greeter\",\"method\":\"hi\",\"args\":[\"trinity\"]}")
                        .body()));
                assertEquals(true, byFullType.get("ok"));
                assertEquals("bean-hi trinity", byFullType.get("result"));

                Map<String, Object> bySimpleType = object(parse(sendRaw(port, "POST", "/invoke",
                        "{\"bean\":\"Greeter\",\"method\":\"hi\",\"args\":[\"morpheus\"]}").body()));
                assertEquals(true, bySimpleType.get("ok"));
                assertEquals("bean-hi morpheus", bySimpleType.get("result"));

                Map<String, Object> typedArgs = object(parse(sendRaw(port, "POST", "/invoke",
                        "{\"bean\":\"Greeter\",\"method\":\"describe\",\"args\":[\"x\", 5, true]}").body()));
                assertEquals(true, typedArgs.get("ok"));
                assertEquals("x:5:true", typedArgs.get("result"));

                Map<String, Object> nullArg = object(parse(sendRaw(port, "POST", "/invoke",
                        "{\"bean\":\"greeterBean\",\"method\":\"nullable\",\"args\":[null]}").body()));
                assertEquals(true, nullArg.get("ok"));
                assertEquals("was-null", nullArg.get("result"));
            } finally {
                Thread.currentThread().setContextClassLoader(previous);
            }
        }
    }

    @Test
    void invokeReportsMissingBeanMissingMethodThrownExceptionInvalidJsonAndWrongMethod() throws Exception {
        Path classes = compileStub();
        try (URLClassLoader loader = new URLClassLoader(new URL[]{classes.toUri().toURL()},
                AgentControlServerInvokeTest.class.getClassLoader())) {
            ClassLoader previous = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(loader);
            try (AgentControlServer server = startServer()) {
                int port = server.port();

                HttpResponse<String> missingBean = sendRaw(port, "POST", "/invoke",
                        "{\"bean\":\"noSuchBean\",\"method\":\"hi\"}");
                assertEquals(404, missingBean.statusCode());
                Map<String, Object> missingBeanJson = object(parse(missingBean.body()));
                assertEquals(false, missingBeanJson.get("ok"));
                assertTrue(String.valueOf(missingBeanJson.get("error")).contains("noSuchBean"),
                        String.valueOf(missingBeanJson.get("error")));

                HttpResponse<String> missingMethod = sendRaw(port, "POST", "/invoke",
                        "{\"bean\":\"greeterBean\",\"method\":\"nope\"}");
                assertEquals(404, missingMethod.statusCode());
                Map<String, Object> missingMethodJson = object(parse(missingMethod.body()));
                assertEquals(false, missingMethodJson.get("ok"));
                assertTrue(String.valueOf(missingMethodJson.get("error")).contains("nope"),
                        String.valueOf(missingMethodJson.get("error")));

                HttpResponse<String> thrown = sendRaw(port, "POST", "/invoke",
                        "{\"bean\":\"greeterBean\",\"method\":\"fail\"}");
                assertEquals(500, thrown.statusCode());
                Map<String, Object> thrownJson = object(parse(thrown.body()));
                assertEquals(false, thrownJson.get("ok"));
                assertTrue(String.valueOf(thrownJson.get("error")).contains("bean boom"),
                        String.valueOf(thrownJson.get("error")));

                // 异常隔离：后续请求仍可用
                HttpResponse<String> alive = sendRaw(port, "POST", "/invoke",
                        "{\"bean\":\"greeterBean\",\"method\":\"hi\",\"args\":[\"alive\"]}");
                assertEquals(200, alive.statusCode());
                assertEquals("bean-hi alive", object(parse(alive.body())).get("result"));

                HttpResponse<String> badJson = sendRaw(port, "POST", "/invoke", "{bad json");
                assertEquals(400, badJson.statusCode());
                Map<String, Object> badJsonResp = object(parse(badJson.body()));
                assertEquals(false, badJsonResp.get("ok"));
                assertTrue(String.valueOf(badJsonResp.get("error")).contains("JSON"),
                        String.valueOf(badJsonResp.get("error")));

                HttpResponse<String> notObject = sendRaw(port, "POST", "/invoke", "[]");
                assertEquals(400, notObject.statusCode());
                assertEquals(false, object(parse(notObject.body())).get("ok"));

                HttpResponse<String> empty = sendRaw(port, "POST", "/invoke", "");
                assertEquals(400, empty.statusCode());
                assertEquals(false, object(parse(empty.body())).get("ok"));

                HttpResponse<String> getInvoke = sendRaw(port, "GET", "/invoke", null);
                assertEquals(405, getInvoke.statusCode());
                assertEquals("POST", getInvoke.headers().firstValue("Allow").orElse(""));
                Map<String, Object> getJson = object(parse(getInvoke.body()));
                assertFalse(!getJson.containsKey("error"));
            } finally {
                Thread.currentThread().setContextClassLoader(previous);
            }
        }
    }

    private AgentControlServer startServer() throws IOException {
        AgentControlServer server = new AgentControlServer(0, "1.2.3-test", "enhanced",
                List.of(tempDir.resolve("classes")), null, () -> { });
        server.start();
        return server;
    }

    private Path compileStub() throws IOException {
        Path sourceDir = tempDir.resolve("src");
        Path outputDir = tempDir.resolve("stub-classes");
        Files.createDirectories(outputDir);
        Path registryFile = writeSource(sourceDir, "lab.watt.hotreload.plugin.spring.SpringContextRegistry",
                REGISTRY_SOURCE);
        Path greeterFile = writeSource(sourceDir, "lab.watt.hotreload.stub.Greeter", GREETER_SOURCE);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK JavaCompiler is unavailable");
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager =
                     compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units =
                    fileManager.getJavaFileObjects(registryFile.toFile(), greeterFile.toFile());
            List<String> options = List.of("-d", outputDir.toString(), "-encoding", "UTF-8");
            Boolean ok = compiler.getTask(null, fileManager, diagnostics, options, null, units).call();
            if (!Boolean.TRUE.equals(ok)) {
                String messages = diagnostics.getDiagnostics().stream()
                        .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                        .map(Diagnostic::toString)
                        .collect(Collectors.joining(System.lineSeparator()));
                throw new IllegalStateException("stub compilation failed:\n" + messages);
            }
        }
        return outputDir;
    }

    private static Path writeSource(Path sourceDir, String className, String source) throws IOException {
        Path file = sourceDir.resolve(className.replace('.', '/') + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, source, StandardCharsets.UTF_8);
        return file;
    }

    private static HttpResponse<String> sendRaw(int port, String method, String path, String body)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json");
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

    @Test
    void listMethodsReturnsSignaturesForClassAndBean() throws Exception {
        Path classes = compileStub();
        try (URLClassLoader loader = new URLClassLoader(new URL[]{classes.toUri().toURL()},
                AgentControlServerInvokeTest.class.getClassLoader())) {
            ClassLoader previous = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(loader);
            try (AgentControlServer server = startServer()) {
                int port = server.port();

                // 按类名枚举方法
                HttpResponse<String> classResp = sendRaw(port, "GET",
                        "/list-methods?className=lab.watt.hotreload.stub.Greeter", null);
                assertEquals(200, classResp.statusCode());
                Map<String, Object> classJson = object(parse(classResp.body()));
                assertEquals(true, classJson.get("ok"));
                assertEquals("lab.watt.hotreload.stub.Greeter", classJson.get("className"));
                List<Map<String, Object>> classMethods = (List<Map<String, Object>>) classJson.get("methods");
                assertTrue(classMethods.size() >= 4, "至少应包含 4 个方法");
                assertTrue(classMethods.stream().anyMatch(m -> "hi".equals(m.get("name"))),
                        "应包含 hi 方法");
                assertTrue(classMethods.stream().anyMatch(m -> "describe".equals(m.get("name"))),
                        "应包含 describe 方法");

                // 按 bean 名枚举方法
                HttpResponse<String> beanResp = sendRaw(port, "GET",
                        "/list-methods?bean=greeterBean", null);
                assertEquals(200, beanResp.statusCode());
                Map<String, Object> beanJson = object(parse(beanResp.body()));
                assertEquals(true, beanJson.get("ok"));
                assertEquals("lab.watt.hotreload.stub.Greeter", beanJson.get("className"));
                List<Map<String, Object>> beanMethods = (List<Map<String, Object>>) beanJson.get("methods");
                assertTrue(beanMethods.stream().anyMatch(m -> "hi".equals(m.get("name"))),
                        "bean 模式应包含 hi 方法");

                // 缺少参数返回 400
                HttpResponse<String> missing = sendRaw(port, "GET", "/list-methods", null);
                assertEquals(400, missing.statusCode());

                // 不存在的类返回 404
                HttpResponse<String> notFound = sendRaw(port, "GET",
                        "/list-methods?className=com.example.NoSuchClass", null);
                assertEquals(404, notFound.statusCode());

                // GET 方法校验：POST 返回 405
                HttpResponse<String> postMethod = sendRaw(port, "POST",
                        "/list-methods?className=lab.watt.hotreload.stub.Greeter", null);
                assertEquals(405, postMethod.statusCode());
                assertEquals("GET", postMethod.headers().firstValue("Allow").orElse(""));
            } finally {
                Thread.currentThread().setContextClassLoader(previous);
            }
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
