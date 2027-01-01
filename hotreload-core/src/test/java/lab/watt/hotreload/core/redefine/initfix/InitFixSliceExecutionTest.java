package lab.watt.hotreload.core.redefine.initfix;

import lab.watt.hotreload.core.redefine.InstanceFieldInitSupport;
import lab.watt.hotreload.core.redefine.TestClassCompiler;
import lab.watt.hotreload.core.redefine.TrackedInstances;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实切片执行测试：defineHiddenClass + invoke 验证返回值正确。
 */
class InitFixSliceExecutionTest {

    @TempDir
    Path tempDir;

    @Test
    void multiGetfieldSliceExecutesCorrectly() throws Exception {
        String[] pk = uniqueHost("SumTarget");
        String pkg = pk[0];
        String host = pk[1];
        String sn = simpleName(host);
        String v1 = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private int a = 1;\n"
                + "    private int b = 2;\n"
                + "    private int sum;\n"
                + "    public " + sn + "() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private int a = 1;\n"
                + "    private int b = 2;\n"
                + "    private int sum;\n"
                + "    public " + sn + "() { this.sum = this.a + this.b; }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("exec-multi"))) {
            Class<?> targetClass = defineTracked(compiler, host, v1);
            Object instance = targetClass.getDeclaredConstructor().newInstance();
            assertTrue(TrackedInstances.hasTracked(targetClass));
            InitFixPlan plan = analyze(compiler, host, v2, targetClass, Set.of("a:I", "b:I"));
            assertTrue(InitFixEngine.hasInstanceFieldWork(plan), "sum 字段应有实例字段补丁工作");
            InitFixRuntimeDriver.ApplySummary summary = InitFixEngine.apply(plan, targetClass);
            assertEquals(1, summary.outcomes().size(), "应只有一个字段补丁(sum)");
            assertEquals(1, summary.outcomes().get(0).written(), "sum 应被写入");
            assertEquals(0, summary.outcomes().get(0).failed(), "不应有失败");
            assertEquals(3, field(targetClass, instance, "sum"), "sum 应为 a+b=3");
        }
    }

    @Test
    void paramBacktrackSliceExecutesCorrectly() throws Exception {
        String[] pk = uniqueHost("CleanTarget");
        String pkg = pk[0];
        String host = pk[1];
        String sn = simpleName(host);
        String v1 = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private final String raw;\n"
                + "    private String clean;\n"
                + "    public " + sn + "(String raw) { this.raw = raw; }\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private final String raw;\n"
                + "    private String clean;\n"
                + "    public " + sn + "(String raw) { this.raw = raw; this.clean = raw.trim(); }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("exec-backtrack"))) {
            Class<?> targetClass = defineTracked(compiler, host, v1);
            java.lang.reflect.Constructor<?> ctor = targetClass.getDeclaredConstructor(String.class);
            ctor.setAccessible(true);
            Object instance = ctor.newInstance("  hello  ");
            assertTrue(TrackedInstances.hasTracked(targetClass));
            InitFixPlan plan = analyze(compiler, host, v2, targetClass, Set.of("raw:Ljava/lang/String;"));
            assertTrue(InitFixEngine.hasInstanceFieldWork(plan), "clean 字段应有实例字段补丁工作");
            InitFixRuntimeDriver.ApplySummary summary = InitFixEngine.apply(plan, targetClass);
            assertEquals(1, summary.outcomes().size());
            assertEquals(1, summary.outcomes().get(0).written(), "clean 应被写入");
            assertEquals(0, summary.outcomes().get(0).failed(), "不应有失败");
            assertEquals("hello", field(targetClass, instance, "clean"), "clean 应为 raw.trim()");
        }
    }

    @Test
    void delegateConstructorNotTreatedAsRoot() throws Exception {
        String[] pk = uniqueHost("DelegateTarget");
        String pkg = pk[0];
        String host = pk[1];
        String sn = simpleName(host);
        String v1 = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private final int base;\n"
                + "    private int extra;\n"
                + "    public " + sn + "(int x) { this.base = x; }\n"
                + "    public " + sn + "() { this(5); }\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private final int base;\n"
                + "    private int extra;\n"
                + "    public " + sn + "(int x) { this.base = x; this.extra = x * 2; }\n"
                + "    public " + sn + "() { this(5); }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("exec-delegate"))) {
            Class<?> targetClass = defineTracked(compiler, host, v1);
            java.lang.reflect.Constructor<?> ctor = targetClass.getDeclaredConstructor(int.class);
            ctor.setAccessible(true);
            Object instance = ctor.newInstance(5);
            assertTrue(TrackedInstances.hasTracked(targetClass));
            InitFixPlan plan = analyze(compiler, host, v2, targetClass, Set.of("base:I"));
            InitFixFieldResult extraResult = plan.results().get("extra");
            assertNotNull(extraResult, "extra 字段应在分析结果中");
            assertEquals(InitFixFieldResult.Status.PATCHED, extraResult.status(),
                    "委托构造器不应被误当 root，extra 应通过 root 构造器分析为 PATCHED");
            assertTrue(InitFixEngine.hasInstanceFieldWork(plan), "extra 字段应有实例字段补丁工作");
            InitFixRuntimeDriver.ApplySummary summary = InitFixEngine.apply(plan, targetClass);
            assertEquals(1, summary.outcomes().size());
            assertEquals(1, summary.outcomes().get(0).written(), "extra 应被写入");
            assertEquals(0, summary.outcomes().get(0).failed(), "不应有失败");
            assertEquals(10, field(targetClass, instance, "extra"), "extra 应为 base*2=10");
        }
    }

    private static Class<?> defineTracked(TestClassCompiler compiler, String host, String v1Source) throws Exception {
        compiler.compileV1(host, v1Source);
        compiler.publishV1(host);
        byte[] raw = Files.readAllBytes(compiler.watchRoot().resolve(host.replace('.', '/') + ".class"));
        byte[] instrumented = InstanceFieldInitSupport.instrumentConstructors(raw);
        return MethodHandles.lookup().defineClass(instrumented);
    }

    private static InitFixPlan analyze(TestClassCompiler compiler, String host, String v2Source,
                                        Class<?> targetClass, Set<String> oldFieldKeys) throws Exception {
        compiler.publishV2(host, v2Source);
        byte[] v2Bytes = Files.readAllBytes(compiler.watchRoot().resolve(host.replace('.', '/') + ".class"));
        return InitFixEngine.analyze(host, targetClass, oldFieldKeys, v2Bytes, targetClass.getClassLoader());
    }

    private static Object field(Class<?> type, Object instance, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    private static String simpleName(String host) { return host.substring(host.lastIndexOf('.') + 1); }

    private static String[] uniqueHost(String simpleName) {
        String suffix = Long.toHexString(System.nanoTime());
        return new String[]{"lab.watt.hotreload.core.redefine.initfix",
                "lab.watt.hotreload.core.redefine.initfix." + simpleName + suffix};
    }
}