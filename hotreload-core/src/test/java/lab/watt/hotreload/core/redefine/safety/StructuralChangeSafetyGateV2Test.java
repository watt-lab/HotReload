package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.redefine.safety.ClassStructureDiff;
import lab.watt.hotreload.core.redefine.safety.LocalClassGuard;
import lab.watt.hotreload.core.redefine.safety.SafetyCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StructuralChangeSafetyGate} v2 单测：覆盖字段/静态/枚举/Record/局部类/匿名合成/父类 Phase1
 * 规则与 code/hint 断言。
 */
class StructuralChangeSafetyGateV2Test {

    @TempDir
    Path tempDir;

    // 字段类型变化 → FIELD_TYPE_CHANGED 拒绝
    @Test
    void fieldTypeChangedRejected() throws Exception {
        String pkg = uniquePackage("v2-fieldtype");
        String target = pkg + ".Target";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public int count = 1; }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public String count = \"1\"; }\n";
        assertReject(target, v1, v2, SafetyCode.FIELD_TYPE_CHANGED);
    }

    // static 翻转 → FIELD_STATIC_FLIP 拒绝
    @Test
    void staticFlipRejected() throws Exception {
        String pkg = uniquePackage("v2-staticflip");
        String target = pkg + ".Target";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public int count = 1; }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public static int count = 1; }\n";
        assertReject(target, v1, v2, SafetyCode.FIELD_STATIC_FLIP);
    }

    // 静态字段初值变化 → 放行（不得拒绝）
    @Test
    void staticFieldInitValueChangeAllowed() throws Exception {
        String pkg = uniquePackage("v2-staticinit");
        String target = pkg + ".Target";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public static int count = 1; }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public static int count = 2; }\n";
        assertAllow(target, v1, v2);
    }

    // 枚举尾部追加 → ENUM_TAIL_APPEND_ALLOWED 放行
    @Test
    void enumTailAppendAllowed() throws Exception {
        String pkg = uniquePackage("v2-enum-tail");
        String target = pkg + ".Color";
        String v1 = "package " + pkg + ";\n"
                + "public enum Color { RED, GREEN }\n";
        String v2 = "package " + pkg + ";\n"
                + "public enum Color { RED, GREEN, BLUE }\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("enum-tail"))) {
            compiler.compileV1(target, v1);
            Class<?> targetClass = compiler.loadV1(target);
            compiler.publishV1(target);
            compiler.publishV2(target, v2);
            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(Set.of(target), new Class<?>[]{targetClass});
            StructuralChangeSafetyGate.Decision decision = gate.check(target, List.of(targetClass), bytes(compiler, target));
            assertTrue(decision.allowed(), "枚举尾部追加应放行");
            assertEquals(SafetyCode.ENUM_TAIL_APPEND_ALLOWED, decision.code());
        }
    }

    // 枚举重排 → ENUM_ORDER_CHANGED 拒绝
    @Test
    void enumReorderRejected() throws Exception {
        String pkg = uniquePackage("v2-enum-reorder");
        String target = pkg + ".Color";
        String v1 = "package " + pkg + ";\n"
                + "public enum Color { RED, GREEN }\n";
        String v2 = "package " + pkg + ";\n"
                + "public enum Color { GREEN, RED }\n";
        assertReject(target, v1, v2, SafetyCode.ENUM_ORDER_CHANGED);
    }

    // Record 组件变化 → RECORD_COMPONENT_CHANGED 拒绝
    @Test
    void recordComponentChangedRejected() throws Exception {
        String pkg = uniquePackage("v2-record");
        String target = pkg + ".Point";
        String v1 = "package " + pkg + ";\n"
                + "public record Point(int x, int y) { }\n";
        String v2 = "package " + pkg + ";\n"
                + "public record Point(int x, int y, int z) { }\n";
        assertReject(target, v1, v2, SafetyCode.RECORD_COMPONENT_CHANGED);
    }

    // 局部类 EnclosingMethod 变化 → LOCAL_CLASS_DRIFT 拒绝
    @Test
    void localClassEnclosingChangedRejected() throws Exception {
        String pkg = uniquePackage("v2-local");
        String host = pkg + ".Host";
        String local = pkg + ".Host$1Local";
        String v1 = "package " + pkg + ";\n"
                + "public class Host {\n"
                + "    void run() {\n"
                + "        class Local implements Runnable { public void run() { } }\n"
                + "        Runnable r = new Local();\n"
                + "    }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Host {\n"
                + "    void go() {\n"
                + "        class Local implements Runnable { public void run() { } }\n"
                + "        Runnable r = new Local();\n"
                + "    }\n"
                + "}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("local"))) {
            compiler.compileV1(host, v1);
            compiler.publishV1(host);
            ClassStructureDiff.ClassInfo oldInfo = ClassStructureDiff.fromBytes(bytes(compiler, local));
            compiler.publishV2(host, v2);
            ClassStructureDiff.ClassInfo newInfo = ClassStructureDiff.fromBytes(bytes(compiler, local));
            assertTrue(LocalClassGuard.hasDrift(local.replace('.', '/'), oldInfo, newInfo, null),
                    "局部类 EnclosingMethod 变化应判定漂移");
        }
    }

    // 匿名类 schema 变化 → ANONYMOUS_SYNTHETIC_SCHEMA_CHANGED 拒绝
    @Test
    void anonymousSchemaChangedRejected() throws Exception {
        String pkg = uniquePackage("v2-anon");
        String host = pkg + ".Host";
        String anon = pkg + ".Host$1";
        String v1 = "package " + pkg + ";\n"
                + "public class Host {\n"
                + "    Runnable r = new Runnable() { public void run() { } };\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Host {\n"
                + "    Runnable r = new Runnable() { int extra = 1; public void run() { } };\n"
                + "}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("anon"))) {
            compiler.compileV1(host, v1);
            Class<?> anonClass = compiler.loadV1(anon);
            compiler.publishV1(host);
            compiler.publishV2(host, v2);
            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(Set.of(anon), new Class<?>[]{anonClass});
            StructuralChangeSafetyGate.Decision decision = gate.check(anon, List.of(anonClass), bytes(compiler, anon));
            assertFalse(decision.allowed(), "匿名类 schema 变化应拒绝");
            assertEquals(SafetyCode.ANONYMOUS_SYNTHETIC_SCHEMA_CHANGED, decision.code());
        }
    }

    // 父类实例字段变化且有已加载子类 → SUPERCLASS_FIELD_DRIFT 拒绝
    @Test
    void parentInstanceFieldDriftPhase1Rejected() throws Exception {
        String pkg = uniquePackage("v2-parent");
        String parent = pkg + ".Parent";
        String child = pkg + ".Child";
        String v1 = "package " + pkg + ";\n"
                + "public class Parent { public String value() { return \"v1\"; } }\n"
                + "class Child extends Parent { }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Parent { private int extra = 1; public String value() { return \"v2\"; } }\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("parent"))) {
            compiler.compileV1(parent, v1);
            Class<?> parentClass = compiler.loadV1(parent);
            Class<?> childClass = compiler.loadV1(child);
            compiler.publishV1(parent);
            compiler.publishV2(parent, v2);
            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(Set.of(parent),
                    new Class<?>[]{parentClass, childClass});
            StructuralChangeSafetyGate.Decision decision = gate.check(parent, List.of(parentClass), bytes(compiler, parent));
            assertFalse(decision.allowed(), "父类实例字段变化且存在已加载子类应拒绝");
            assertEquals(SafetyCode.SUPERCLASS_FIELD_DRIFT, decision.code());
            assertTrue(decision.hint().contains("重启"), "hint 应含重启");
        }
    }

    // hint 内容断言：拒绝 hint 含类名 + 重启
    @Test
    void rejectHintContainsRestart() throws Exception {
        String pkg = uniquePackage("v2-hint");
        String target = pkg + ".Target";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public int count = 1; }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public String count = \"1\"; }\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("hint"))) {
            compiler.compileV1(target, v1);
            Class<?> targetClass = compiler.loadV1(target);
            compiler.publishV1(target);
            compiler.publishV2(target, v2);
            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(Set.of(target), new Class<?>[]{targetClass});
            StructuralChangeSafetyGate.Decision decision = gate.check(target, List.of(targetClass), bytes(compiler, target));
            assertFalse(decision.allowed());
            assertTrue(decision.hint().contains(target), "hint 应含类名");
            assertTrue(decision.hint().contains("重启"), "hint 应含重启");
        }
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void assertReject(String target, String v1, String v2, SafetyCode expected) throws Exception {
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("reject-" + System.nanoTime()))) {
            compiler.compileV1(target, v1);
            Class<?> targetClass = compiler.loadV1(target);
            compiler.publishV1(target);
            compiler.publishV2(target, v2);
            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(Set.of(target), new Class<?>[]{targetClass});
            StructuralChangeSafetyGate.Decision decision = gate.check(target, List.of(targetClass), bytes(compiler, target));
            assertFalse(decision.allowed(), "应拒绝: " + target);
            assertEquals(expected, decision.code(), "code 不符: " + decision);
            assertTrue(decision.hint().contains("重启"), "hint 应含重启");
        }
    }

    private void assertAllow(String target, String v1, String v2) throws Exception {
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("allow-" + System.nanoTime()))) {
            compiler.compileV1(target, v1);
            Class<?> targetClass = compiler.loadV1(target);
            compiler.publishV1(target);
            compiler.publishV2(target, v2);
            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(Set.of(target), new Class<?>[]{targetClass});
            StructuralChangeSafetyGate.Decision decision = gate.check(target, List.of(targetClass), bytes(compiler, target));
            assertTrue(decision.allowed(), "应放行: " + decision);
        }
    }

    private byte[] bytes(TestClassCompiler compiler, String className) throws Exception {
        String relative = className.replace('.', '/') + ".class";
        return Files.readAllBytes(compiler.watchRoot().resolve(relative));
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.v2." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }
}
