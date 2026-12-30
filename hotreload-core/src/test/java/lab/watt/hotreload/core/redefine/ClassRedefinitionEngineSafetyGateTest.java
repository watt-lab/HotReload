package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 危险结构变更安全门集成测试：
 * 删除被外部已加载类引用的方法/字段时拒绝提交并提示重启；
 * 仅改方法体/删除无读者成员时正常提交；父类增实例字段且存在已加载子类时拒绝并提示重启。
 */
class ClassRedefinitionEngineSafetyGateTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 1) 删除被外部已加载类引用的方法：拒绝重定义
    // ------------------------------------------------------------------

    @Test
    void rejectsDeletingMethodReferencedByLoadedExternalClass() throws Exception {
        String pkg = uniquePackage("gate-method");
        String target = pkg + ".GateTarget";
        String v1 = "package " + pkg + ";\n\n"
                + "public class GateTarget {\n"
                + "    public String value() {\n"
                + "        return \"v1\";\n"
                + "    }\n"
                + "    public int count = 1;\n"
                + "}\n\n"
                + "class GateReader {\n"
                + "    String read(GateTarget target) {\n"
                + "        return target.value();\n"
                + "    }\n"
                + "    int readField(GateTarget target) {\n"
                + "        return target.count;\n"
                + "    }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class GateTarget {\n"
                + "    public String other() {\n"
                + "        return \"v2\";\n"
                + "    }\n"
                + "    public int count = 1;\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("gate-method"))) {
            compiler.compileV1(target, v1);
            Class<?> targetClass = compiler.loadV1(target);
            Class<?> readerClass = compiler.loadV1(pkg + ".GateReader");
            compiler.publishV2(target, v2);

            FakeInstrumentation fake = new FakeInstrumentation(targetClass, readerClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

            RedefinitionResult result = engine.redefine(List.of(target));

            assertTrue(fake.definitions().isEmpty(), "存在外部读者时不得提交 redefineClasses");
            assertTrue(result.redefined().isEmpty());
            assertTrue(result.skipped().contains(target), result.skipped().toString());
            assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("重启")),
                    "删除外部引用的方法应给出重启 hint: " + result.failureHints());
            assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("GateReader")),
                    "hint 应指出外部读者: " + result.failureHints());
        }
    }

    // ------------------------------------------------------------------
    // 2) 删除被外部已加载类引用的字段：拒绝重定义
    // ------------------------------------------------------------------

    @Test
    void rejectsDeletingFieldReferencedByLoadedExternalClass() throws Exception {
        String pkg = uniquePackage("gate-field");
        String target = pkg + ".GateFieldTarget";
        String v1 = "package " + pkg + ";\n\n"
                + "public class GateFieldTarget {\n"
                + "    public int count = 1;\n"
                + "    public String value() {\n"
                + "        return \"v1\";\n"
                + "    }\n"
                + "}\n\n"
                + "class GateFieldReader {\n"
                + "    int read(GateFieldTarget target) {\n"
                + "        return target.count;\n"
                + "    }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class GateFieldTarget {\n"
                + "    public String value() {\n"
                + "        return \"v1\";\n"
                + "    }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("gate-field"))) {
            compiler.compileV1(target, v1);
            Class<?> targetClass = compiler.loadV1(target);
            Class<?> readerClass = compiler.loadV1(pkg + ".GateFieldReader");
            compiler.publishV2(target, v2);

            FakeInstrumentation fake = new FakeInstrumentation(targetClass, readerClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

            RedefinitionResult result = engine.redefine(List.of(target));

            assertTrue(fake.definitions().isEmpty(), "存在外部字段读者时不得提交 redefineClasses");
            assertTrue(result.redefined().isEmpty());
            assertTrue(result.skipped().contains(target), result.skipped().toString());
            assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("重启")),
                    "删除外部引用的字段应给出重启 hint: " + result.failureHints());
            assertTrue(result.failureHints().stream().anyMatch(h -> h.contains("GateFieldReader")),
                    "hint 应指出外部读者: " + result.failureHints());
        }
    }

    // ------------------------------------------------------------------
    // 3) 仅改方法体 + 删除无读者方法：正常提交
    // ------------------------------------------------------------------

    @Test
    void allowsBodyChangeAndDeletingUnreferencedMember() throws Exception {
        String pkg = uniquePackage("gate-safe");
        String target = pkg + ".GateSafeTarget";
        String v1 = "package " + pkg + ";\n\n"
                + "public class GateSafeTarget {\n"
                + "    public String value() {\n"
                + "        return \"v1\";\n"
                + "    }\n"
                + "    public String unused() {\n"
                + "        return \"unused\";\n"
                + "    }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class GateSafeTarget {\n"
                + "    public String value() {\n"
                + "        return \"v2\";\n"
                + "    }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("gate-safe"))) {
            compiler.compileV1(target, v1);
            Class<?> targetClass = compiler.loadV1(target);
            compiler.publishV2(target, v2);

            FakeInstrumentation fake = new FakeInstrumentation(targetClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

            RedefinitionResult result = engine.redefine(List.of(target));

            assertTrue(result.failed().isEmpty(), result.failed().toString());
            assertTrue(result.skipped().isEmpty(), result.skipped().toString());
            assertEquals(List.of(targetClass), result.redefined());
            assertEquals(1, fake.definitions().size());
        }
    }

    // ------------------------------------------------------------------
    // 4) 父类增实例字段且存在已加载子类：拒绝并提示重启
    // ------------------------------------------------------------------

    @Test
    void rejectsParentAddingInstanceFieldWhenLoadedSubclassExists() throws Exception {
        String pkg = uniquePackage("gate-parent");
        String parent = pkg + ".ParentGate";
        String v1 = "package " + pkg + ";\n\n"
                + "public class ParentGate {\n"
                + "    public String value() {\n"
                + "        return \"v1\";\n"
                + "    }\n"
                + "}\n\n"
                + "class ChildGate extends ParentGate {\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class ParentGate {\n"
                + "    private int extra = 1;\n"
                + "    public String value() {\n"
                + "        return \"v2\";\n"
                + "    }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("gate-parent"))) {
            compiler.compileV1(parent, v1);
            Class<?> parentClass = compiler.loadV1(parent);
            Class<?> childClass = compiler.loadV1(pkg + ".ChildGate");
            compiler.publishV2(parent, v2);

            FakeInstrumentation fake = new FakeInstrumentation(parentClass, childClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

            RedefinitionResult result = engine.redefine(List.of(parent));

            assertTrue(fake.definitions().isEmpty(), "父类布局变更且存在已加载子类时不得提交 redefineClasses");
            assertTrue(result.redefined().isEmpty());
            assertFalse(result.skipped().isEmpty(), "应跳过父类重定义");
            assertTrue(result.skipped().contains(parent), result.skipped().toString());
            assertTrue(result.failureHints().stream()
                            .anyMatch(h -> h.contains("重启") && h.contains("子类")),
                    "应提示子类布局变更需重启: " + result.failureHints());
        }
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.gate." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }
}
