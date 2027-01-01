package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.instrument.ClassDefinition;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ClassRedefinitionEngine} 与实例跟踪的集成测试：
 * 存在 tracked 实例时提交字节补构造器钩子且摘要仍按原始字节记录；
 * 无 tracked 实例时提交字节保持与文件字节一致。
 */
class InstanceFieldInitEngineTest {

    @TempDir
    Path tempDir;

    @Test
    void submitsConstructorHookWhenTrackedInstancesExistAndKeepsRawDigest() throws Exception {
        String pkg = uniquePackage("tracked");
        String host = pkg + ".TrackTarget";
        String v1 = source(pkg, "TrackTarget", "v1", false);
        String v2 = source(pkg, "TrackTarget", "v2", true);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("tracked"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Object instance = hostClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(host, v2);
                Path classFile = classFile(compiler.watchRoot(), host);
                byte[] v2Bytes = Files.readAllBytes(classFile);

                FakeInstrumentation fake = new FakeInstrumentation(hostClass);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

                RedefinitionResult result = engine.redefine(List.of(host));
                assertEquals(List.of(hostClass), result.redefined(), "重定义应成功: " + result);
                // 两阶段 Schema-First：Phase A 骨架 + Phase C 最终字节，共 2 次 redefine
                assertEquals(2, fake.definitions().size(),
                        "存在 tracked 实例且新增带初值实例字段应触发两阶段（A 骨架 + C 最终）");
                byte[] submitted = fake.definitions().get(fake.definitions().size() - 1).getDefinitionClassFile();
                assertFalse(java.util.Arrays.equals(v2Bytes, submitted),
                        "存在 tracked 实例时提交字节应包含构造器钩子");
                assertTrue(containsAscii(submitted, "lab/watt/hotreload/core/redefine/TrackedInstances"));
                assertNull(InstanceFieldInitSupport.instrumentConstructorsIfNeeded(submitted),
                        "提交字节已含钩子，不应重复插桩");

                // 摘要按未插桩原始字节记录：磁盘字节未变时再次 redefine 应跳过
                RedefinitionResult again = engine.redefine(List.of(host));
                assertTrue(again.redefined().isEmpty(), "摘要应仍匹配原始字节，跳过未变类");
                assertEquals(2, fake.definitions().size());
            } finally {
                TrackedInstances.clear(hostClass);
            }
        }
    }

    @Test
    void submitsRawBytesWhenNoTrackedInstances() throws Exception {
        String pkg = uniquePackage("untracked");
        String host = pkg + ".UntrackedTarget";
        String v1 = source(pkg, "UntrackedTarget", "v1", false);
        String v2 = source(pkg, "UntrackedTarget", "v2", true);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("untracked"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            Path classFile = classFile(compiler.watchRoot(), host);
            byte[] v2Bytes = Files.readAllBytes(classFile);

            FakeInstrumentation fake = new FakeInstrumentation(hostClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

            RedefinitionResult result = engine.redefine(List.of(host));
            assertEquals(List.of(hostClass), result.redefined(), "重定义应成功: " + result);
            assertEquals(1, fake.definitions().size());
            ClassDefinition definition = fake.definitions().get(0);
            assertArrayEquals(v2Bytes, definition.getDefinitionClassFile(),
                    "无 tracked 实例时提交字节应等于原始 v2 字节");
        }
    }

    private static String source(String pkg, String simpleName, String version, boolean addField) {
        return "package " + pkg + ";\n\n"
                + "public class " + simpleName + " {\n"
                + "    private int base = 1;\n"
                + (addField ? "    private int added = 7;\n" : "")
                + "    public " + simpleName + "() { }\n"
                + "    public String value() { return \"" + version + "\"; }\n"
                + "}\n";
    }

    private static boolean containsAscii(byte[] bytes, String text) {
        return new String(bytes, StandardCharsets.ISO_8859_1).contains(text);
    }

    private static Path classFile(Path root, String className) {
        return root.resolve(className.replace('.', '/') + ".class");
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.instance.engine." + base
                + Long.toHexString(System.nanoTime());
    }
}
