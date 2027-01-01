package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.redefine.offset.OffsetGateConfig;
import lab.watt.hotreload.core.redefine.safety.SafetyCode;
import org.junit.jupiter.api.AfterEach;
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
 * 偏移/布局安全门集成到 {@link StructuralChangeSafetyGate} 的单测（WS-D / T304）：
 * 启用偏移门后，父类实例字段变化按偏移持有者判决；未命中放行、命中拒绝、删除冲突、多级继承。
 */
class StructuralChangeSafetyGateOffsetIntegrationTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void resetConfig() {
        OffsetGateConfig.setEnabled(false);
    }

    /** 无持有者：父类新增实例字段 + 已加载子类 → 放行。 */
    @Test
    void noHolderParentAddFieldAllowed() throws Exception {
        OffsetGateConfig.setEnabled(true);
        String pkg = pkg("allow");
        String parent = pkg + ".Parent";
        String v1 = "package " + pkg + ";\n"
                + "public class Parent { public int base = 1; }\n"
                + "class Child extends Parent { }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Parent { public int base = 1; public int extra = 9; }\n"
                + "class Child extends Parent { }\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("allow"))) {
            c.compileV1(parent, v1);
            Class<?> parentClass = c.loadV1(parent);
            Class<?> childClass = c.loadV1(pkg + ".Child");
            c.publishV1(parent);
            c.publishV2(parent, v2);
            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(Set.of(parent),
                    new Class<?>[]{parentClass, childClass});
            StructuralChangeSafetyGate.Decision d = gate.check(parent, List.of(parentClass), bytes(c, parent));
            assertTrue(d.allowed(), "无持有者时父类新增字段应放行: " + d);
            assertEquals(SafetyCode.ADDED_INSTANCE_FIELDS_ALLOWED, d.code());
        }
    }

    /** Atomic 持有者命中漂移字段 → OFFSET_BINDING_DRIFT 拒绝。 */
    @Test
    void holderDriftRejected() throws Exception {
        OffsetGateConfig.setEnabled(true);
        String pkg = pkg("reject");
        String parent = pkg + ".Parent";
        String v1 = "package " + pkg + ";\n"
                + "import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;\n"
                + "public class Parent { public int base = 1; }\n"
                + "class Child extends Parent { }\n"
                + "class Holder {\n"
                + "  private static final AtomicIntegerFieldUpdater<Parent> UPDATER =\n"
                + "      AtomicIntegerFieldUpdater.newUpdater(Parent.class, \"extra\");\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n"
                + "import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;\n"
                + "public class Parent { public int base = 1; public int extra = 9; }\n"
                + "class Child extends Parent { }\n"
                + "class Holder {\n"
                + "  private static final AtomicIntegerFieldUpdater<Parent> UPDATER =\n"
                + "      AtomicIntegerFieldUpdater.newUpdater(Parent.class, \"extra\");\n"
                + "}\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("reject"))) {
            c.compileV1(parent, v1);
            Class<?> parentClass = c.loadV1(parent);
            Class<?> childClass = c.loadV1(pkg + ".Child");
            Class<?> holderClass = c.loadV1(pkg + ".Holder");
            c.publishV1(parent);
            c.publishV2(parent, v2);
            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(Set.of(parent),
                    new Class<?>[]{parentClass, childClass, holderClass});
            StructuralChangeSafetyGate.Decision d = gate.check(parent, List.of(parentClass), bytes(c, parent));
            assertFalse(d.allowed(), "持有者命中漂移应拒绝: " + d);
            assertEquals(SafetyCode.OFFSET_BINDING_DRIFT, d.code());
            assertTrue(d.hint().contains("重启"), "hint 应含重启");
        }
    }

    /** 删除字段且持有者缓存其旧偏移 → DELETED_FIELD_OFFSET_CONFLICT 拒绝。 */
    @Test
    void deletedFieldConflictRejected() throws Exception {
        OffsetGateConfig.setEnabled(true);
        String pkg = pkg("deleted");
        String parent = pkg + ".Parent";
        String v1 = "package " + pkg + ";\n"
                + "import sun.misc.Unsafe;\n"
                + "public class Parent { public int count = 1; public int base = 2; }\n"
                + "class Child extends Parent { }\n"
                + "class Holder {\n"
                + "  public long offset() throws Exception {\n"
                + "    Unsafe u = UnsafeHolder.unsafe();\n"
                + "    java.lang.reflect.Field f = Parent.class.getDeclaredField(\"count\");\n"
                + "    return u.objectFieldOffset(f);\n"
                + "  }\n"
                + "}\n"
                + "class UnsafeHolder {\n"
                + "  static Unsafe unsafe() throws Exception {\n"
                + "    java.lang.reflect.Field f = Unsafe.class.getDeclaredField(\"theUnsafe\");\n"
                + "    f.setAccessible(true);\n"
                + "    return (Unsafe) f.get(null);\n"
                + "  }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n"
                + "import sun.misc.Unsafe;\n"
                + "public class Parent { public int base = 2; }\n"
                + "class Child extends Parent { }\n"
                + "class Holder {\n"
                + "  public long offset() throws Exception {\n"
                + "    Unsafe u = UnsafeHolder.unsafe();\n"
                + "    java.lang.reflect.Field f = Parent.class.getDeclaredField(\"count\");\n"
                + "    return u.objectFieldOffset(f);\n"
                + "  }\n"
                + "}\n"
                + "class UnsafeHolder {\n"
                + "  static Unsafe unsafe() throws Exception {\n"
                + "    java.lang.reflect.Field f = Unsafe.class.getDeclaredField(\"theUnsafe\");\n"
                + "    f.setAccessible(true);\n"
                + "    return (Unsafe) f.get(null);\n"
                + "  }\n"
                + "}\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("deleted"))) {
            c.compileV1(parent, v1);
            Class<?> parentClass = c.loadV1(parent);
            Class<?> childClass = c.loadV1(pkg + ".Child");
            Class<?> holderClass = c.loadV1(pkg + ".Holder");
            c.publishV1(parent);
            c.publishV2(parent, v2);
            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(Set.of(parent),
                    new Class<?>[]{parentClass, childClass, holderClass});
            StructuralChangeSafetyGate.Decision d = gate.check(parent, List.of(parentClass), bytes(c, parent));
            assertFalse(d.allowed(), "删除字段且持有者缓存旧偏移应拒绝: " + d);
            assertEquals(SafetyCode.DELETED_FIELD_OFFSET_CONFLICT, d.code());
        }
    }

    /** 多级继承（3 层）+ 无持有者 → 放行。 */
    @Test
    void multiLevelNoHolderAllowed() throws Exception {
        OffsetGateConfig.setEnabled(true);
        String pkg = pkg("multi");
        String root = pkg + ".Root";
        String v1 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; }\n"
                + "class Mid extends Root { public int mid = 2; }\n"
                + "class Leaf extends Mid { public int leaf = 3; }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; public int extra = 9; }\n"
                + "class Mid extends Root { public int mid = 2; }\n"
                + "class Leaf extends Mid { public int leaf = 3; }\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("multi"))) {
            c.compileV1(root, v1);
            Class<?> rootClass = c.loadV1(root);
            Class<?> midClass = c.loadV1(pkg + ".Mid");
            Class<?> leafClass = c.loadV1(pkg + ".Leaf");
            c.publishV1(root);
            c.publishV2(root, v2);
            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(Set.of(root),
                    new Class<?>[]{rootClass, midClass, leafClass});
            StructuralChangeSafetyGate.Decision d = gate.check(root, List.of(rootClass), bytes(c, root));
            assertTrue(d.allowed(), "多级继承无持有者应放行: " + d);
        }
    }

    /** 多级继承（3 层）+ 偏移持有者绑定子孙类字段 → 子孙字段偏移漂移应拒绝。 */
    @Test
    void descendantHolderDriftRejected() throws Exception {
        OffsetGateConfig.setEnabled(true);
        String pkg = pkg("descendant");
        String root = pkg + ".Root";
        String prefix = "package " + pkg + ";\n"
                + "import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;\n";
        String holder = "class Holder {\n"
                + "  private static final AtomicIntegerFieldUpdater<Mid> UPDATER =\n"
                + "      AtomicIntegerFieldUpdater.newUpdater(Mid.class, \"mid\");\n"
                + "}\n";
        String v1 = prefix
                + "public class Root { public int base = 1; }\n"
                + "class Mid extends Root { public volatile int mid = 2; }\n"
                + "class Leaf extends Mid { public int leaf = 3; }\n"
                + holder;
        String v2 = prefix
                + "public class Root { public int base = 1; public int extra = 9; }\n"
                + "class Mid extends Root { public volatile int mid = 2; }\n"
                + "class Leaf extends Mid { public int leaf = 3; }\n"
                + holder;
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("descendant"))) {
            c.compileV1(root, v1);
            Class<?> rootClass = c.loadV1(root);
            Class<?> midClass = c.loadV1(pkg + ".Mid");
            Class<?> leafClass = c.loadV1(pkg + ".Leaf");
            Class<?> holderClass = c.loadV1(pkg + ".Holder");
            c.publishV1(root);
            c.publishV2(root, v2);
            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(Set.of(root),
                    new Class<?>[]{rootClass, midClass, leafClass, holderClass});
            StructuralChangeSafetyGate.Decision d = gate.check(root, List.of(rootClass), bytes(c, root));
            assertFalse(d.allowed(), "子孙类字段偏移持有者应拒绝漂移: " + d);
            assertEquals(SafetyCode.OFFSET_BINDING_DRIFT, d.code());
        }
    }

    private static byte[] bytes(TestClassCompiler c, String className) throws Exception {
        return Files.readAllBytes(c.watchRoot().resolve(className.replace('.', '/') + ".class"));
    }

    private static String pkg(String base) {
        return "lab.watt.hotreload.generated.offset.integ." + base + Long.toHexString(System.nanoTime());
    }
}
