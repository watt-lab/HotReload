package lab.watt.hotreload.core.debug;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DebugToolkit 测试：JSON 解析、反射 invoke（class/bean 模式、参数转换、错误码）与 Groovy stub。
 */
class DebugToolkitTest {

    @TempDir
    Path tempDir;

    public enum Color {
        RED, GREEN
    }

    public static class Fixture {

        public Fixture() {
        }

        public static int sum(int a, int b) {
            return a + b;
        }

        public static long longEcho(long value) {
            return value;
        }

        public static double doubleEcho(double value) {
            return value;
        }

        public static boolean boolEcho(boolean value) {
            return value;
        }

        public static char charEcho(char value) {
            return value;
        }

        public static String color(Color color) {
            return "color:" + color.name();
        }

        public static String join(String[] parts) {
            return String.join("|", parts);
        }

        public static String overloaded(int value) {
            return "int:" + value;
        }

        public static String overloaded(String value) {
            return "string:" + value;
        }

        public static String nullable(String value) {
            return value == null ? "was-null" : "value:" + value;
        }

        private static String secret(String value) {
            return "secret:" + value;
        }

        public static String noArgs() {
            return "no-args";
        }

        public static String boom() {
            throw new IllegalStateException("kaboom");
        }

        public static void doNothing() {
        }

        public String instanceHello(String name) {
            return "hello " + name;
        }
    }

    public static class NoDefaultCtor {

        public NoDefaultCtor(int value) {
        }

        public String ping() {
            return "pong";
        }
    }

    // ------------------------------------------------------------------ JSON

    @Test
    void parseJsonHandlesObjectsArraysAndLiterals() throws Exception {
        Object parsed = DebugToolkit.parseJson(
                "{\"a\":1,\"b\":-2.5e1,\"c\":\"x\\n\\u0041\\\"y\",\"d\":[true,false,null],\"e\":{}}");
        Map<?, ?> map = (Map<?, ?>) parsed;
        assertEquals(1L, map.get("a"));
        assertEquals(-25.0, (Double) map.get("b"), 0.0001);
        assertEquals("x\nA\"y", map.get("c"));
        assertEquals(Arrays.asList(Boolean.TRUE, Boolean.FALSE, null), map.get("d"));
        assertEquals(Map.of(), map.get("e"));

        assertEquals(List.of(), DebugToolkit.parseJson(" [ ] "));
        assertEquals(Boolean.TRUE, DebugToolkit.parseJson("true"));
        assertNull(DebugToolkit.parseJson("null"));
    }

    @Test
    void parseJsonRejectsInvalidInput() {
        for (String bad : new String[]{"", "   ", "{", "{\"a\":}", "[1,]", "tru", "{\"a\":1} extra", "{\"a\" 1}"}) {
            DebugToolkit.DebugException e = assertThrows(DebugToolkit.DebugException.class,
                    () -> DebugToolkit.parseJson(bad), "应拒绝: " + bad);
            assertEquals(400, e.status(), "状态码应为 400: " + bad);
        }
    }

    // ------------------------------------------------------------------ invoke: className 模式

    @Test
    void invokeStaticMethodsWithPrimitiveEnumArrayAndPrivateAccess() throws Exception {
        String className = Fixture.class.getName();

        DebugToolkit.InvokeResult sum = DebugToolkit.invoke(className, null, "sum", List.of("2", "3"));
        assertEquals("5", sum.result());
        assertEquals("java.lang.Integer", sum.resultType());
        assertTrue(sum.elapsedMs() >= 0L);

        assertEquals("42", DebugToolkit.invoke(className, null, "longEcho", List.of("42")).result());
        assertEquals("java.lang.Long", DebugToolkit.invoke(className, null, "longEcho", List.of("42")).resultType());
        assertEquals("1.5", DebugToolkit.invoke(className, null, "doubleEcho", List.of("1.5")).result());
        assertEquals("true", DebugToolkit.invoke(className, null, "boolEcho", List.of("TRUE")).result());
        assertEquals("x", DebugToolkit.invoke(className, null, "charEcho", List.of("x")).result());
        assertEquals("color:GREEN", DebugToolkit.invoke(className, null, "color", List.of("green")).result());
        assertEquals("color:RED", DebugToolkit.invoke(className, null, "color", List.of("RED")).result());
        assertEquals("a|b|c", DebugToolkit.invoke(className, null, "join", List.of("a,b,c")).result());
        assertEquals("secret:s", DebugToolkit.invoke(className, null, "secret", List.of("s")).result());
        assertEquals("no-args", DebugToolkit.invoke(className, null, "noArgs", null).result());

        DebugToolkit.InvokeResult instance = DebugToolkit.invoke(className, null, "instanceHello", List.of("bob"));
        assertEquals("hello bob", instance.result());
        assertEquals("java.lang.String", instance.resultType());

        DebugToolkit.InvokeResult nothing = DebugToolkit.invoke(className, null, "doNothing", List.of());
        assertNull(nothing.result());
        assertNull(nothing.resultType());
    }

    @Test
    void invokePrefersStringOverloadAndHandlesNullArg() throws Exception {
        String className = Fixture.class.getName();
        assertEquals("string:5", DebugToolkit.invoke(className, null, "overloaded", List.of("5")).result());
        assertEquals("was-null", DebugToolkit.invoke(className, null, "nullable",
                Arrays.asList((String) null)).result());
        assertEquals("value:x", DebugToolkit.invoke(className, null, "nullable", List.of("x")).result());
    }

    @Test
    void invokeReportsExpectedErrorStatuses() throws Exception {
        String className = Fixture.class.getName();

        DebugToolkit.DebugException noMethod = assertThrows(DebugToolkit.DebugException.class,
                () -> DebugToolkit.invoke(className, null, "missing", List.of()));
        assertEquals(404, noMethod.status());

        DebugToolkit.DebugException noClass = assertThrows(DebugToolkit.DebugException.class,
                () -> DebugToolkit.invoke("no.such.Clazz", null, "x", List.of()));
        assertEquals(404, noClass.status());
        assertTrue(noClass.getMessage().contains("no.such.Clazz"));

        DebugToolkit.DebugException badArgs = assertThrows(DebugToolkit.DebugException.class,
                () -> DebugToolkit.invoke(className, null, "sum", List.of("a", "b")));
        assertEquals(400, badArgs.status());

        DebugToolkit.DebugException badEnum = assertThrows(DebugToolkit.DebugException.class,
                () -> DebugToolkit.invoke(className, null, "color", List.of("BLUE")));
        assertEquals(400, badEnum.status());

        DebugToolkit.DebugException badChar = assertThrows(DebugToolkit.DebugException.class,
                () -> DebugToolkit.invoke(className, null, "charEcho", List.of("xy")));
        assertEquals(400, badChar.status());

        DebugToolkit.DebugException missingMethod = assertThrows(DebugToolkit.DebugException.class,
                () -> DebugToolkit.invoke(className, null, " ", List.of()));
        assertEquals(400, missingMethod.status());

        DebugToolkit.DebugException missingTarget = assertThrows(DebugToolkit.DebugException.class,
                () -> DebugToolkit.invoke(null, null, "sum", List.of("1", "2")));
        assertEquals(400, missingTarget.status());

        DebugToolkit.DebugException thrown = assertThrows(DebugToolkit.DebugException.class,
                () -> DebugToolkit.invoke(className, null, "boom", List.of()));
        assertEquals(500, thrown.status());
        assertTrue(thrown.getMessage().contains("kaboom"));

        DebugToolkit.DebugException noCtor = assertThrows(DebugToolkit.DebugException.class,
                () -> DebugToolkit.invoke(NoDefaultCtor.class.getName(), null, "ping", List.of()));
        assertEquals(500, noCtor.status());
        assertTrue(noCtor.getMessage().contains("no no-arg constructor"));
    }

    // ------------------------------------------------------------------ invoke: bean 模式（Spring stub）

    @Test
    void invokeBeanModeUsesSpringContextRegistryFromClassLoader() throws Exception {
        Path classes = compile("lab.watt.hotreload.plugin.spring.SpringContextRegistry", String.join("\n",
                "package lab.watt.hotreload.plugin.spring;",
                "public class SpringContextRegistry {",
                "    public static java.util.List<Object> getActiveContexts() {",
                "        return java.util.List.of(new Ctx());",
                "    }",
                "    public static class Ctx {",
                "        public Object getBean(String name) {",
                "            if (\"greeter\".equals(name)) return new Greeter();",
                "            throw new IllegalStateException(\"No bean named '\" + name + \"' available\");",
                "        }",
                "    }",
                "    public static class Greeter {",
                "        public String hi(String name) { return \"bean-hi \" + name; }",
                "        public String fail() { throw new IllegalStateException(\"bean boom\"); }",
                "    }",
                "}"));

        try (URLClassLoader loader = new URLClassLoader(new URL[]{classes.toUri().toURL()},
                DebugToolkitTest.class.getClassLoader())) {
            ClassLoader previous = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(loader);
            try {
                DebugToolkit.InvokeResult result = DebugToolkit.invoke(null, "greeter", "hi", List.of("neo"));
                assertEquals("bean-hi neo", result.result());
                assertEquals("java.lang.String", result.resultType());

                DebugToolkit.DebugException missing = assertThrows(DebugToolkit.DebugException.class,
                        () -> DebugToolkit.invoke(null, "missing", "hi", List.of("x")));
                assertEquals(404, missing.status());
                assertTrue(missing.getMessage().contains("missing"));

                DebugToolkit.DebugException failed = assertThrows(DebugToolkit.DebugException.class,
                        () -> DebugToolkit.invoke(null, "greeter", "fail", List.of()));
                assertEquals(500, failed.status());
                assertTrue(failed.getMessage().contains("bean boom"));

                DebugToolkit.DebugException badMethod = assertThrows(DebugToolkit.DebugException.class,
                        () -> DebugToolkit.invoke(null, "greeter", "nope", List.of()));
                assertEquals(404, badMethod.status());
            } finally {
                Thread.currentThread().setContextClassLoader(previous);
            }
        }
    }

    @Test
    void invokeBeanModeWithoutSpringPluginReturns404() {
        DebugToolkit.DebugException e = assertThrows(DebugToolkit.DebugException.class,
                () -> DebugToolkit.invoke(null, "someBean", "run", List.of()));
        assertEquals(404, e.status());
        assertTrue(e.getMessage().contains("Spring"));
    }

    // ------------------------------------------------------------------ groovy

    @Test
    void groovyMissingReturns501AndEmptyScriptReturns400() {
        DebugToolkit.DebugException empty = assertThrows(DebugToolkit.DebugException.class,
                () -> DebugToolkit.evaluateGroovy("  "));
        assertEquals(400, empty.status());

        DebugToolkit.DebugException missing = assertThrows(DebugToolkit.DebugException.class,
                () -> DebugToolkit.evaluateGroovy("1 + 1"));
        assertEquals(501, missing.status());
        assertTrue(missing.getMessage().contains("Groovy is not on the classpath"));
    }

    @Test
    void groovyStubFromTestClassLoaderEvaluatesAndPropagatesErrors() throws Exception {
        Path classes = compile("groovy.lang.GroovyShell", String.join("\n",
                "package groovy.lang;",
                "public class GroovyShell {",
                "    public GroovyShell() {}",
                "    public Object evaluate(String script) {",
                "        if (\"boom\".equals(script)) throw new IllegalStateException(\"groovy boom\");",
                "        if (\"nil\".equals(script)) return null;",
                "        return \"stub:\" + script;",
                "    }",
                "}"));

        try (URLClassLoader loader = new URLClassLoader(new URL[]{classes.toUri().toURL()},
                DebugToolkitTest.class.getClassLoader())) {
            ClassLoader previous = Thread.currentThread().getContextClassLoader();
            Thread.currentThread().setContextClassLoader(loader);
            try {
                assertEquals("stub:1 + 1", DebugToolkit.evaluateGroovy("1 + 1"));
                assertNull(DebugToolkit.evaluateGroovy("nil"));

                DebugToolkit.DebugException failed = assertThrows(DebugToolkit.DebugException.class,
                        () -> DebugToolkit.evaluateGroovy("boom"));
                assertEquals(500, failed.status());
                assertTrue(failed.getMessage().contains("groovy boom"));

                DebugToolkit.DebugException empty = assertThrows(DebugToolkit.DebugException.class,
                        () -> DebugToolkit.evaluateGroovy(""));
                assertEquals(400, empty.status());
            } finally {
                Thread.currentThread().setContextClassLoader(previous);
            }
        }
    }

    private Path compile(String className, String source) throws IOException {
        Path sourceDir = tempDir.resolve("src");
        Path outputDir = tempDir.resolve("classes-" + className.hashCode());
        Path sourceFile = sourceDir.resolve(className.replace('.', '/') + ".java");
        Files.createDirectories(sourceFile.getParent());
        Files.writeString(sourceFile, source, StandardCharsets.UTF_8);
        Files.createDirectories(outputDir);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK JavaCompiler is unavailable");
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager =
                     compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjects(sourceFile.toFile());
            List<String> options = List.of("-d", outputDir.toString(), "-encoding", "UTF-8");
            Boolean ok = compiler.getTask(null, fileManager, diagnostics, options, null, units).call();
            if (!Boolean.TRUE.equals(ok)) {
                String messages = diagnostics.getDiagnostics().stream()
                        .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                        .map(Diagnostic::toString)
                        .collect(Collectors.joining(System.lineSeparator()));
                throw new IllegalStateException("compilation failed for " + className + ":\n" + messages);
            }
        }
        return outputDir;
    }
}
