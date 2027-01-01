package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.redefine.initfix.InitFixLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 匿名/合成类安全边界端到端测试：
 * <ul>
 *   <li>已加载匿名类捕获变量（字段表/构造器 schema）变化 → 拒绝且宿主同原子组一起中止；</li>
 *   <li>同一会话恢复原捕获结构/仅改方法体后可正常重定义（自愈，不永久卡死、不重复记账/刷屏）。</li>
 * </ul>
 */
class ClassRedefinitionEngineAnonymousSafetyTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 1) 匿名类 schema 变化（新增捕获变量）→ 拒绝且宿主同原子组一起中止
    // ------------------------------------------------------------------

    @Test
    void anonymousSchemaChangeAbortsHostAtomicGroup() throws Exception {
        String pkg = uniquePackage("anonschema");
        String host = pkg + ".AnonHost";
        String anon1 = host + "$1";
        // v1：匿名类捕获 1 个局部变量；v2：捕获 2 个局部变量（字段表/构造器 schema 变化）
        String v1 = anonHostSource(pkg, """
                public int run() {
                    int captured = 1;
                    return new A() { public int tag() { return captured; } }.tag();
                }
                """);
        String v2 = anonHostSource(pkg, """
                public int run() {
                    int captured = 1;
                    int extra = 2;
                    return new A() { public int tag() { return captured + extra; } }.tag();
                }
                """);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("anonschema"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Class<?> anonClass = compiler.loadV1(anon1);
            clearClassFiles(compiler.watchRoot());
            compiler.publishV2(host, v2);

            FakeInstrumentation fake = new FakeInstrumentation(hostClass, anonClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

            RedefinitionResult result = engine.redefine(List.of(host, anon1));

            // 整组中止：宿主与匿名类都不得进 redefined
            assertTrue(result.redefined().isEmpty(),
                    "匿名类 schema 变化时宿主同原子组不得进 redefined: " + result);
            assertTrue(result.skipped().contains(anon1),
                    "schema 漂移的旧匿名类应跳过: " + result);
            assertTrue(result.failed().stream().anyMatch(f -> f.startsWith(host + ":")),
                    "宿主应因同组 schema 漂移标记失败: " + result);
            assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("重启")),
                    "整组中止应给出重启诊断: " + result.failureHints());
            // 不提交任何定义（fail-closed）
            assertTrue(fake.definitions().isEmpty(),
                    "schema 漂移整组中止不得提交任何定义: " + fake.definitions());
        }
    }

    // ------------------------------------------------------------------
    // 2) 自愈：schema 漂移中止后，恢复原捕获结构（仅改方法体）→ 正常重定义
    // ------------------------------------------------------------------

    @Test
    void anonymousSchemaDriftSelfHealsAfterStructureRestored() throws Exception {
        String pkg = uniquePackage("anonselfheal");
        String host = pkg + ".AnonHost";
        String anon1 = host + "$1";
        String v1 = anonHostSource(pkg, """
                public int run() {
                    int captured = 1;
                    return new A() { public int tag() { return captured; } }.tag();
                }
                """);
        String v2 = anonHostSource(pkg, """
                public int run() {
                    int captured = 1;
                    int extra = 2;
                    return new A() { public int tag() { return captured + extra; } }.tag();
                }
                """);
        // v3：恢复原捕获结构（仅把方法体改回 1 个变量，等价于原 schema）
        String v3 = anonHostSource(pkg, """
                public int run() {
                    int captured = 3;
                    return new A() { public int tag() { return captured; } }.tag();
                }
                """);

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("anonselfheal"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Class<?> anonClass = compiler.loadV1(anon1);
            clearClassFiles(compiler.watchRoot());

            // 第一轮：v2 schema 漂移 → 整组中止
            compiler.publishV2(host, v2);
            FakeInstrumentation fake = new FakeInstrumentation(hostClass, anonClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
            RedefinitionResult first = engine.redefine(List.of(host, anon1));
            assertTrue(first.redefined().isEmpty(), "schema 漂移应整组中止: " + first);
            int failedAfterFirst = first.failed().size();

            // 第二轮：发布 v3（恢复原捕获结构），同一会话应自愈成功
            compiler.publishV2(host, v3);
            FakeInstrumentation fake2 = new FakeInstrumentation(hostClass, anonClass);
            ClassRedefinitionEngine engine2 =
                    new ClassRedefinitionEngine(fake2.proxy(), List.of(compiler.watchRoot()));
            RedefinitionResult second = engine2.redefine(List.of(host, anon1));
            assertFalse(second.redefined().isEmpty(),
                    "恢复原捕获结构后应自愈成功重定义: " + second);
            assertTrue(second.redefined().contains(hostClass)
                            && second.redefined().contains(anonClass),
                    "自愈应重定义宿主与匿名类: " + second);
            // 不重复记账/刷屏：第二轮 failed 不应比第一轮更多（无新增失败）
            assertTrue(second.failed().size() <= failedAfterFirst,
                    "自愈后不应新增失败/重复记账: " + second);
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static String anonHostSource(String pkg, String body) {
        return "package " + pkg + ";\n\n"
                + "public class AnonHost {\n"
                + "    public interface A { int tag(); }\n"
                + body
                + "}\n";
    }

    private static void clearClassFiles(Path root) throws Exception {
        if (!java.nio.file.Files.isDirectory(root)) {
            return;
        }
        try (java.util.stream.Stream<Path> stream = java.nio.file.Files.walk(root)) {
            stream.filter(java.nio.file.Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".class"))
                    .forEach(p -> {
                        try {
                            java.nio.file.Files.deleteIfExists(p);
                        } catch (Exception ignored) {
                            // ignore
                        }
                    });
        }
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.anon." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }
}
