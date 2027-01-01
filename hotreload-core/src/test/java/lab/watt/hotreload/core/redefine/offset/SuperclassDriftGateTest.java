package lab.watt.hotreload.core.redefine.offset;

import lab.watt.hotreload.core.redefine.TestClassCompiler;
import lab.watt.hotreload.core.redefine.safety.ClassStructureDiff;
import lab.watt.hotreload.core.redefine.safety.SafetyCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SuperclassDriftGate} 单测：无持有者放行 / 命中拒绝 / 删除冲突 / 扫描不完整 fail-closed。
 */
class SuperclassDriftGateTest {

    @TempDir
    Path tempDir;

    @Test
    void noHolderAddedFieldAllowed() throws Exception {
        GateInput g = build(pkg("noholder"), v1Parent(), v2ParentAdded());
        OffsetBindingIndex index = new OffsetBindingIndex();
        index.markScanComplete(true);
        SuperclassDriftGate.Verdict v = SuperclassDriftGate.decide(
                g.className, g.oldInfo, g.newInfo, g.diff, index, g.loadedBytes, g.loaded);
        assertTrue(v.applicable(), "应适用判定");
        assertTrue(v.allowed(), "无持有者时新增字段漂移应放行: " + v.reason());
    }

    @Test
    void holderDriftRejected() throws Exception {
        GateInput g = build(pkg("holder"), v1Parent(), v2ParentAdded());
        OffsetBindingIndex index = new OffsetBindingIndex();
        index.markScanComplete(true);
        index.add(g.holderInternal, g.parentInternal, "extra", OffsetBindingIndex.Kind.ATOMIC_FIELD_UPDATER, "clinit");
        SuperclassDriftGate.Verdict v = SuperclassDriftGate.decide(
                g.className, g.oldInfo, g.newInfo, g.diff, index, g.loadedBytes, g.loaded);
        assertTrue(v.applicable());
        assertFalse(v.allowed());
        assertEquals(SafetyCode.OFFSET_BINDING_DRIFT, v.code());
    }

    @Test
    void deletedFieldConflictRejected() throws Exception {
        GateInput g = build(pkg("deleted"), v1ParentWithCount(), v2ParentRemovedCount());
        OffsetBindingIndex index = new OffsetBindingIndex();
        index.markScanComplete(true);
        index.add(g.holderInternal, g.parentInternal, "count", OffsetBindingIndex.Kind.UNSAFE_OFFSET, "m");
        SuperclassDriftGate.Verdict v = SuperclassDriftGate.decide(
                g.className, g.oldInfo, g.newInfo, g.diff, index, g.loadedBytes, g.loaded);
        assertTrue(v.applicable());
        assertFalse(v.allowed());
        assertEquals(SafetyCode.DELETED_FIELD_OFFSET_CONFLICT, v.code());
    }

    @Test
    void scanIncompleteFailClosed() throws Exception {
        GateInput g = build(pkg("incomplete"), v1Parent(), v2ParentAdded());
        OffsetBindingIndex index = new OffsetBindingIndex();
        index.markScanComplete(false);
        SuperclassDriftGate.Verdict v = SuperclassDriftGate.decide(
                g.className, g.oldInfo, g.newInfo, g.diff, index, g.loadedBytes, g.loaded);
        assertTrue(v.applicable());
        assertFalse(v.allowed());
        assertEquals(SafetyCode.OFFSET_BINDING_DRIFT, v.code());
    }

    @Test
    void noLoadedSubclassNotApplicable() throws Exception {
        GateInput g = build(pkg("nosub"), v1Parent(), v2ParentAdded());
        // loaded 不含子类
        Class<?>[] loadedOnlyParent = new Class<?>[]{g.parentClass};
        OffsetBindingIndex index = new OffsetBindingIndex();
        index.markScanComplete(true);
        SuperclassDriftGate.Verdict v = SuperclassDriftGate.decide(
                g.className, g.oldInfo, g.newInfo, g.diff, index, g.loadedBytes, loadedOnlyParent);
        assertFalse(v.applicable(), "无已加载子类时不适用（放行）");
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private record GateInput(String className, String parentInternal, String holderInternal,
                             ClassStructureDiff.ClassInfo oldInfo, ClassStructureDiff.ClassInfo newInfo,
                             ClassStructureDiff.DiffResult diff, Map<String, byte[]> loadedBytes,
                             Class<?>[] loaded, Class<?> parentClass) {
    }

    private static String pkg(String base) {
        return "lab.watt.hotreload.generated.offset.gate." + base + Long.toHexString(System.nanoTime());
    }

    private static String v1Parent() {
        return "public class Parent { public int base = 1; }\n"
                + "class Child extends Parent { }\n"
                + "class Holder { }\n";
    }

    private static String v2ParentAdded() {
        return "public class Parent { public int base = 1; public int extra = 9; }\n"
                + "class Child extends Parent { }\n"
                + "class Holder { }\n";
    }

    private static String v1ParentWithCount() {
        return "public class Parent { public int count = 1; public int base = 2; }\n"
                + "class Child extends Parent { }\n"
                + "class Holder { }\n";
    }

    private static String v2ParentRemovedCount() {
        return "public class Parent { public int base = 2; }\n"
                + "class Child extends Parent { }\n"
                + "class Holder { }\n";
    }

    private static String fullSource(String pkg, String body) {
        return "package " + pkg + ";\n" + body;
    }

    private GateInput build(String pkg, String v1Body, String v2Body) throws Exception {
        String parent = pkg + ".Parent";
        String child = pkg + ".Child";
        String holder = pkg + ".Holder";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("gate-" + System.nanoTime()))) {
            c.compileV1(parent, fullSource(pkg, v1Body));
            Class<?> parentClass = c.loadV1(parent);
            Class<?> childClass = c.loadV1(child);
            Class<?> holderClass = c.loadV1(holder);
            byte[] oldBytes = readClass(parentClass);
            Map<String, byte[]> loadedBytes = new LinkedHashMap<>();
            loadedBytes.put(parentClass.getName().replace('.', '/'), oldBytes);
            loadedBytes.put(childClass.getName().replace('.', '/'), readClass(childClass));
            loadedBytes.put(holderClass.getName().replace('.', '/'), readClass(holderClass));

            c.publishV2(parent, fullSource(pkg, v2Body));
            byte[] newBytes = Files.readAllBytes(c.watchRoot().resolve(parent.replace('.', '/') + ".class"));

            ClassStructureDiff.ClassInfo oldInfo = ClassStructureDiff.fromBytes(oldBytes);
            ClassStructureDiff.ClassInfo newInfo = ClassStructureDiff.fromBytes(newBytes);
            ClassStructureDiff.DiffResult diff = ClassStructureDiff.diff(oldInfo, newInfo);
            return new GateInput(parent, parent.replace('.', '/'), holder.replace('.', '/'),
                    oldInfo, newInfo, diff, loadedBytes,
                    new Class<?>[]{parentClass, childClass, holderClass}, parentClass);
        }
    }

    private static byte[] readClass(Class<?> cls) throws Exception {
        try (var in = cls.getClassLoader().getResourceAsStream(cls.getName().replace('.', '/') + ".class")) {
            return in.readAllBytes();
        }
    }
}
