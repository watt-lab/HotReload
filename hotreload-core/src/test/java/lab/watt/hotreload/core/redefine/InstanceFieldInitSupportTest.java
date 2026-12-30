package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.instrument.ClassFileTransformer;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link InstanceFieldInitSupport} 测试：构造器插桩幂等与 transformer 生效范围、
 * 新字段常量初值提取（含不可求值字段跳过）、重定义后写回已跟踪实例。
 */
class InstanceFieldInitSupportTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 构造器插桩与 transformer
    // ------------------------------------------------------------------

    @Test
    void instrumentsAllConstructorsIdempotentlyAndTracksCreatedInstances() throws Exception {
        String pkg = uniquePackage("hook");
        String host = pkg + ".HookTarget";
        String source = "package " + pkg + ";\n\n"
                + "public class HookTarget {\n"
                + "    private final int value;\n"
                + "    public HookTarget() { this.value = 1; }\n"
                + "    public HookTarget(int value) { this.value = value; }\n"
                + "    public HookTarget(boolean flag) {\n"
                + "        if (flag) { this.value = 2; } else { this.value = 3; }\n"
                + "    }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("hook"))) {
            compiler.compileV1(host, source);
            compiler.publishV1(host);
            byte[] raw = Files.readAllBytes(classFile(compiler.watchRoot(), host));

            byte[] instrumented = InstanceFieldInitSupport.instrumentConstructors(raw);
            assertFalse(java.util.Arrays.equals(raw, instrumented), "应写入构造器钩子");
            assertTrue(containsAscii(instrumented, "lab/watt/hotreload/core/redefine/TrackedInstances"));
            assertTrue(containsAscii(instrumented, "register"));

            byte[] again = InstanceFieldInitSupport.instrumentConstructors(instrumented);
            assertArrayEquals(instrumented, again, "重复插桩必须幂等");
            assertNull(InstanceFieldInitSupport.instrumentConstructorsIfNeeded(instrumented),
                    "已含钩子的类不应再次改写");

            ClassLoader parent = InstanceFieldInitSupportTest.class.getClassLoader();
            ByteClassLoader loader = new ByteClassLoader(parent);
            Class<?> hookedClass = loader.define(host, instrumented);
            Object instance = hookedClass.getDeclaredConstructor().newInstance();

            assertTrue(TrackedInstances.hasTracked(hookedClass));
            List<Object> live = TrackedInstances.snapshot(hookedClass);
            assertEquals(1, live.size());
            assertSame(instance, live.get(0));

            Object second = hookedClass.getDeclaredConstructor(int.class).newInstance(5);
            Object third = hookedClass.getDeclaredConstructor(boolean.class).newInstance(true);
            List<Object> afterSecond = TrackedInstances.snapshot(hookedClass);
            assertEquals(3, afterSecond.size());
            assertSame(second, afterSecond.get(1));
            assertSame(third, afterSecond.get(2));
            TrackedInstances.clear(hookedClass);
        }
    }

    @Test
    void transformerOnlyInstrumentsWatchRootClassLoads() throws Exception {
        String pkg = uniquePackage("transform");
        String host = pkg + ".TransformTarget";
        String source = "package " + pkg + ";\n\n"
                + "public class TransformTarget {\n"
                + "    public TransformTarget() { }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("transform"))) {
            compiler.compileV1(host, source);
            compiler.publishV1(host);
            byte[] raw = Files.readAllBytes(classFile(compiler.watchRoot(), host));
            ClassLoader loader = compiler.loadV1(host).getClassLoader();
            String internalName = host.replace('.', '/');

            ClassFileTransformer transformer =
                    InstanceFieldInitSupport.constructorHookTransformer(List.of(compiler.watchRoot()));
            ProtectionDomain watched = watchRootDomain(compiler.watchRoot());

            byte[] transformed = transformer.transform(loader, internalName, null, watched, raw);
            assertNotNull(transformed, "watch 根目录的类加载应被插桩");
            assertTrue(containsAscii(transformed, "TrackedInstances"));
            assertNull(transformer.transform(loader, internalName, null, watched, transformed),
                    "已插桩字节再次经过 transformer 不应重复插桩");

            ProtectionDomain other = watchRootDomain(tempDir.resolve("not-watched"));
            assertNull(transformer.transform(loader, internalName, null, other, raw),
                    "非 watch 根目录的类不应被插桩");
            assertNull(transformer.transform(loader, internalName, Object.class, watched, raw),
                    "重定义阶段不应由类加载 transformer 改写字节");
        }
    }

    // ------------------------------------------------------------------
    // 新字段常量初值提取
    // ------------------------------------------------------------------

    @Test
    void extractsConstantInitializersForNewInstanceFieldsAndSkipsUnresolvable() throws Exception {
        String pkg = uniquePackage("extract");
        String host = pkg + ".InitTarget";
        String v1 = "package " + pkg + ";\n\n"
                + "public class InitTarget {\n"
                + "    private static final int BASE = 10;\n"
                + "    private static final String SUFFIX = new String(\"!\");\n"
                + "    public String version() { return \"v1\"; }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class InitTarget {\n"
                + "    private static final int BASE = 10;\n"
                + "    private static final String SUFFIX = new String(\"!\");\n"
                + "    private static int stat = 3;\n"
                + "    private int count = 7;\n"
                + "    private String label = \"hi\";\n"
                + "    private boolean ok = true;\n"
                + "    private long big = 9L;\n"
                + "    private char ch = 'A';\n"
                + "    private double ratio = 1.5d;\n"
                + "    private float amount = 2.5f;\n"
                + "    private int derived = BASE + 1;\n"
                + "    private String suffix = SUFFIX;\n"
                + "    private String empty = null;\n"
                + "    private int computed = helper();\n"
                + "    private int noInit;\n"
                + "    public String version() { return \"v2\"; }\n"
                + "    private static int helper() { return 42; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("extract"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            byte[] v2Bytes = Files.readAllBytes(classFile(compiler.watchRoot(), host));

            Map<String, Object> values = InstanceFieldInitSupport.extractNewFieldInitializers(oldClass, v2Bytes);
            assertEquals(7, values.get("count"));
            assertEquals("hi", values.get("label"));
            assertEquals(Boolean.TRUE, values.get("ok"));
            assertEquals(9L, values.get("big"));
            assertEquals('A', values.get("ch"));
            assertEquals(1.5d, values.get("ratio"));
            assertEquals(2.5f, values.get("amount"));
            assertEquals(11, values.get("derived"));
            assertEquals("!", values.get("suffix"), "简单 static final 常量应可求值");
            assertTrue(values.containsKey("empty"));
            assertNull(values.get("empty"));
            assertFalse(values.containsKey("computed"), "方法调用初始化表达式应保守跳过");
            assertFalse(values.containsKey("noInit"), "无初始化表达式的字段不应写回");
            assertFalse(values.containsKey("stat"), "静态字段不处理");
        }
    }

    @Test
    void returnsEmptyWhenNoNewInstanceFields() throws Exception {
        String pkg = uniquePackage("nonew");
        String host = pkg + ".NoNewTarget";
        String source = "package " + pkg + ";\n\n"
                + "public class NoNewTarget {\n"
                + "    private int existing = 1;\n"
                + "    public NoNewTarget() { }\n"
                + "}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("nonew"))) {
            compiler.compileV1(host, source);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV1(host);
            byte[] bytes = Files.readAllBytes(classFile(compiler.watchRoot(), host));
            assertTrue(InstanceFieldInitSupport.extractNewFieldInitializers(oldClass, bytes).isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 写回已跟踪实例
    // ------------------------------------------------------------------

    @Test
    void appliesConstantInitializersToTrackedInstances() throws Exception {
        String pkg = uniquePackage("writeback");
        String host = pkg + ".WriteTarget";
        String v1 = "package " + pkg + ";\n\n"
                + "public class WriteTarget {\n"
                + "    public int base = 0;\n"
                + "    public String label = null;\n"
                + "    public WriteTarget() { }\n"
                + "    public String version() { return \"v1\"; }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class WriteTarget {\n"
                + "    public int base = 3;\n"
                + "    public String label = \"filled\";\n"
                + "    public WriteTarget() { }\n"
                + "    public String version() { return \"v2\"; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("writeback"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            Object instance = oldClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(host, v2);
                byte[] v2Bytes = Files.readAllBytes(classFile(compiler.watchRoot(), host));
                // 传入空旧字段集合，模拟这两个字段为本次新增，从而覆盖写回路径
                InstanceFieldInitSupport.applyNewFieldInitializers(oldClass, v2Bytes, Set.of());

                Field base = oldClass.getField("base");
                Field label = oldClass.getField("label");
                assertEquals(3, base.getInt(instance));
                assertEquals("filled", label.get(instance));
            } finally {
                TrackedInstances.clear(oldClass);
            }
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static final class ByteClassLoader extends ClassLoader {
        private ByteClassLoader(ClassLoader parent) {
            super(parent);
        }

        private Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }

    private static boolean containsAscii(byte[] bytes, String text) {
        return new String(bytes, StandardCharsets.ISO_8859_1).contains(text);
    }

    private static Path classFile(Path root, String className) {
        return root.resolve(className.replace('.', '/') + ".class");
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.instance." + base
                + Long.toHexString(System.nanoTime());
    }

    private static ProtectionDomain watchRootDomain(Path root) throws Exception {
        CodeSource codeSource = new CodeSource(root.toUri().toURL(), (Certificate[]) null);
        return new ProtectionDomain(codeSource, null);
    }
}
