package lab.watt.hotreload.core.redefine.initfix;

import lab.watt.hotreload.core.redefine.InstanceFieldInitSupport;
import lab.watt.hotreload.core.redefine.TestClassCompiler;
import lab.watt.hotreload.core.redefine.TrackedInstances;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link InitFixRuntimeDriver} 端到端测试：常量条件写、非零值跳过、浮点位模式、失败隔离、
 * 台账记账、子类实例覆盖。变异说明：去掉条件写判定（总是写）会让
 * {@link #skipsNonZeroExistingValue()} 变红。
 */
class InitFixRuntimeDriverTest {

    @TempDir
    Path tempDir;

    @Test
    void writesConstantToZeroValuedInstances() throws Exception {
        String pkg = uniquePackage("driver");
        String host = pkg + ".DriverTarget";
        String v1 = "package " + pkg + ";\n\npublic class DriverTarget {\n"
                + "    private int count = 0;\n"
                + "    public DriverTarget() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class DriverTarget {\n"
                + "    private int count = 7;\n"
                + "    public DriverTarget() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("driver"))) {
            Class<?> targetClass = defineTracked(compiler, host, v1);
            Object instance = targetClass.getDeclaredConstructor().newInstance();
            assertTrue(TrackedInstances.hasTracked(targetClass));
            InitFixPlan plan = analyze(compiler, host, v2, targetClass, Set.of());
            assertTrue(InitFixEngine.hasInstanceFieldWork(plan));
            InitFixEngine.apply(plan, targetClass);
            assertEquals(7, field(targetClass, instance, "count"));
        }
    }

    @Test
    void skipsNonZeroExistingValue() throws Exception {
        String pkg = uniquePackage("skip");
        String host = pkg + ".SkipTarget";
        String v1 = "package " + pkg + ";\n\npublic class SkipTarget {\n"
                + "    private int base = 5;\n"
                + "    public SkipTarget() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class SkipTarget {\n"
                + "    private int base = 9;\n"
                + "    public SkipTarget() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("skip"))) {
            Class<?> targetClass = defineTracked(compiler, host, v1);
            Object instance = targetClass.getDeclaredConstructor().newInstance();
            InitFixPlan plan = analyze(compiler, host, v2, targetClass, Set.of());
            InitFixEngine.apply(plan, targetClass);
            assertEquals(5, field(targetClass, instance, "base"), "非零运行期值不应被覆盖");
        }
    }

    @Test
    void writesNegativeZeroFloatByBitPattern() throws Exception {
        String pkg = uniquePackage("floatbits");
        String host = pkg + ".FloatTarget";
        String v1 = "package " + pkg + ";\n\npublic class FloatTarget {\n"
                + "    private float f = 0.0f;\n"
                + "    public FloatTarget() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class FloatTarget {\n"
                + "    private float f = -0.0f;\n"
                + "    public FloatTarget() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("floatbits"))) {
            Class<?> targetClass = defineTracked(compiler, host, v1);
            Object instance = targetClass.getDeclaredConstructor().newInstance();
            InitFixPlan plan = analyze(compiler, host, v2, targetClass, Set.of());
            InitFixEngine.apply(plan, targetClass);
            Field field = targetClass.getDeclaredField("f");
            field.setAccessible(true);
            float value = field.getFloat(instance);
            assertEquals(0x80000000, Float.floatToRawIntBits(value), "-0.0f 按位写入");
        }
    }

    @Test
    void isolatesRuntimeFailuresAndRecordsLedger() throws Exception {
        String pkg = uniquePackage("isolate");
        String host = pkg + ".IsolateTarget";
        String v1 = "package " + pkg + ";\n\npublic class IsolateTarget {\n"
                + "    private int bad = 0;\n"
                + "    public IsolateTarget() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class IsolateTarget {\n"
                + "    private int bad = Integer.parseInt(null);\n"
                + "    public IsolateTarget() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("isolate"))) {
            Class<?> targetClass = defineTracked(compiler, host, v1);
            Object instance = targetClass.getDeclaredConstructor().newInstance();
            InitFixPlan plan = analyze(compiler, host, v2, targetClass, Set.of());
            InitFixRuntimeDriver.ApplySummary summary = InitFixEngine.apply(plan, targetClass);
            InitFixRuntimeDriver.FieldOutcome outcome = summary.outcomes().get(0);
            assertTrue(outcome.failed() > 0, "运行期异常应被隔离计数");
            assertTrue(InitFixEngine.ledger().snapshot(targetClass).stream()
                    .anyMatch(s -> s.contains("RUNTIME_EXCEPTION")), "台账应记账 RUNTIME_EXCEPTION");
        }
    }

    @Test
    void coversSubclassInstancesViaSnapshotFor() throws Exception {
        String pkg = uniquePackage("subclass");
        String base = pkg + ".Base";
        String child = pkg + ".Child";
        String v1 = "package " + pkg + ";\n\n"
                + "public class Base {\n"
                + "    public Base() {}\n"
                + "}\n"
                + "class Child extends Base {\n"
                + "    public Child() {}\n"
                + "}\n";
        String baseV2 = "package " + pkg + ";\n\npublic class Base {\n"
                + "    private int count = 3;\n"
                + "    public Base() {}\n"
                + "}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("subclass"))) {
            compiler.compileV1(base, v1);
            compiler.publishV1(base);
            ByteClassLoader loader = new ByteClassLoader(InitFixRuntimeDriverTest.class.getClassLoader());
            Class<?> baseClass = loader.define(base, instrumented(raw(compiler, base)));
            Object baseInstance = baseClass.getDeclaredConstructor().newInstance();
            Class<?> childClass = loader.define(child, instrumented(raw(compiler, child)));
            java.lang.reflect.Constructor<?> childCtor = childClass.getDeclaredConstructor();
            childCtor.setAccessible(true);
            Object childInstance = childCtor.newInstance();
            List<Object> snapshot = TrackedInstances.snapshotFor(baseClass);
            assertTrue(snapshot.contains(childInstance), "snapshotFor 应覆盖已跟踪子类实例");
            assertTrue(snapshot.contains(baseInstance), "snapshotFor 应覆盖基类自身实例");
            // 注：字段值写入依赖真实 redefine（新字段需物理存在），由 Wave 2 集成测试覆盖；
            // 此处验证 T108 snapshotFor 子类枚举能力。
        }
    }

    private static byte[] raw(TestClassCompiler compiler, String host) throws Exception {
        return Files.readAllBytes(compiler.watchRoot().resolve(host.replace('.', '/') + ".class"));
    }

    private static byte[] instrumented(byte[] raw) {
        return InstanceFieldInitSupport.instrumentConstructors(raw);
    }

    // ------------------------------------------------------------------

    private static Class<?> defineTracked(TestClassCompiler compiler, String host, String v1Source)
            throws Exception {
        compiler.compileV1(host, v1Source);
        compiler.publishV1(host);
        byte[] raw = Files.readAllBytes(compiler.watchRoot().resolve(
                host.replace('.', '/') + ".class"));
        byte[] instrumented = InstanceFieldInitSupport.instrumentConstructors(raw);
        ClassLoader parent = InitFixRuntimeDriverTest.class.getClassLoader();
        return new ByteClassLoader(parent).define(host, instrumented);
    }

    private static InitFixPlan analyze(TestClassCompiler compiler, String host, String v2Source,
                                        Class<?> targetClass, Set<String> oldFieldKeys) throws Exception {
        Class<?> oldClass = targetClass;
        compiler.publishV2(host, v2Source);
        byte[] v2Bytes = Files.readAllBytes(compiler.watchRoot().resolve(
                host.replace('.', '/') + ".class"));
        return InitFixEngine.analyze(host, oldClass, oldFieldKeys, v2Bytes,
                targetClass.getClassLoader());
    }

    private static Object field(Class<?> type, Object instance, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.initfix." + base + Long.toHexString(System.nanoTime());
    }

    private static final class ByteClassLoader extends ClassLoader {
        private ByteClassLoader(ClassLoader parent) {
            super(parent);
        }

        private Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }
}
