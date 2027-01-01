package lab.watt.hotreload.core.redefine.offset;

import lab.watt.hotreload.core.redefine.TestClassCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OffsetScanner} 单测：三类偏移持有者识别 + Field.get/set 自愈排除。
 */
class OffsetScannerTest {

    @TempDir
    Path tempDir;

    @Test
    void atomicFieldUpdaterDetected() throws Exception {
        String pkg = uniquePackage("scanner-atomic");
        String target = pkg + ".AtomicHolder";
        String src = "package " + pkg + ";\n"
                + "import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;\n"
                + "public class AtomicHolder {\n"
                + "  private int count;\n"
                + "  private static final AtomicIntegerFieldUpdater<AtomicHolder> UPDATER =\n"
                + "      AtomicIntegerFieldUpdater.newUpdater(AtomicHolder.class, \"count\");\n"
                + "  public void inc() { UPDATER.incrementAndGet(this); }\n"
                + "}\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("atomic"))) {
            c.compileV1(target, src);
            Class<?> cls = c.loadV1(target);
            Map<String, byte[]> bytes = Map.of(cls.getName().replace('.', '/'), classBytes(cls));
            OffsetBindingIndex index = OffsetScanner.scan(new Class<?>[]{cls}, bytes);
            assertTrue(index.hasBindings(), "应识别 AtomicFieldUpdater 持有者");
            OffsetBindingIndex.FieldBinding b = findBinding(index, target, "count", OffsetBindingIndex.Kind.ATOMIC_FIELD_UPDATER);
            assertTrue(b != null, "应存在 AtomicFieldUpdater 绑定");
        }
    }

    @Test
    void varHandleFindVarHandleDetected() throws Exception {
        String pkg = uniquePackage("scanner-vh");
        String target = pkg + ".VhHolder";
        String src = "package " + pkg + ";\n"
                + "import java.lang.invoke.MethodHandles;\n"
                + "import java.lang.invoke.VarHandle;\n"
                + "public class VhHolder {\n"
                + "  private int count;\n"
                + "  private static final VarHandle VH;\n"
                + "  static {\n"
                + "    try { VH = MethodHandles.lookup().findVarHandle(VhHolder.class, \"count\", int.class); }\n"
                + "    catch (Exception e) { throw new RuntimeException(e); }\n"
                + "  }\n"
                + "}\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("vh"))) {
            c.compileV1(target, src);
            Class<?> cls = c.loadV1(target);
            Map<String, byte[]> bytes = Map.of(cls.getName().replace('.', '/'), classBytes(cls));
            OffsetBindingIndex index = OffsetScanner.scan(new Class<?>[]{cls}, bytes);
            OffsetBindingIndex.FieldBinding b = findBinding(index, target, "count", OffsetBindingIndex.Kind.VAR_HANDLE);
            assertTrue(b != null, "应存在 VarHandle 绑定: " + index.all());
        }
    }

    @Test
    void unsafeObjectFieldOffsetDetected() throws Exception {
        String pkg = uniquePackage("scanner-unsafe");
        String target = pkg + ".UnsafeHolder";
        String src = "package " + pkg + ";\n"
                + "import sun.misc.Unsafe;\n"
                + "public class UnsafeHolder {\n"
                + "  private int count;\n"
                + "  public long offset() throws Exception {\n"
                + "    Unsafe unsafe = UnsafeHolder.unsafe();\n"
                + "    java.lang.reflect.Field f = UnsafeHolder.class.getDeclaredField(\"count\");\n"
                + "    return unsafe.objectFieldOffset(f);\n"
                + "  }\n"
                + "  private static Unsafe unsafe() throws Exception {\n"
                + "    java.lang.reflect.Field f = Unsafe.class.getDeclaredField(\"theUnsafe\");\n"
                + "    f.setAccessible(true);\n"
                + "    return (Unsafe) f.get(null);\n"
                + "  }\n"
                + "}\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("unsafe"))) {
            c.compileV1(target, src);
            Class<?> cls = c.loadV1(target);
            Map<String, byte[]> bytes = Map.of(cls.getName().replace('.', '/'), classBytes(cls));
            OffsetBindingIndex index = OffsetScanner.scan(new Class<?>[]{cls}, bytes);
            OffsetBindingIndex.FieldBinding b = findBinding(index, target, "count", OffsetBindingIndex.Kind.UNSAFE_OFFSET);
            assertTrue(b != null, "应存在 Unsafe.objectFieldOffset 绑定: " + index.all());
        }
    }

    @Test
    void fieldGetSetNotRecorded() throws Exception {
        String pkg = uniquePackage("scanner-exclude");
        String target = pkg + ".PlainHolder";
        String src = "package " + pkg + ";\n"
                + "public class PlainHolder {\n"
                + "  private int count;\n"
                + "  public int get() throws Exception { return count; }\n"
                + "  public void set(int v) { count = v; }\n"
                + "}\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("exclude"))) {
            c.compileV1(target, src);
            Class<?> cls = c.loadV1(target);
            Map<String, byte[]> bytes = Map.of(cls.getName().replace('.', '/'), classBytes(cls));
            OffsetBindingIndex index = OffsetScanner.scan(new Class<?>[]{cls}, bytes);
            assertFalse(index.hasBindings(), "Field.get/set 应自愈，不记绑定: " + index.all());
        }
    }

    private static OffsetBindingIndex.FieldBinding findBinding(OffsetBindingIndex index, String holder, String fieldName,
                                                             OffsetBindingIndex.Kind kind) {
        for (OffsetBindingIndex.FieldBinding b : index.all()) {
            if (b.holderClass().replace('.', '/').equals(holder.replace('.', '/'))
                    && fieldName.equals(b.fieldName()) && kind == b.kind()) {
                return b;
            }
        }
        return null;
    }

    private static byte[] classBytes(Class<?> cls) throws Exception {
        try (var in = cls.getClassLoader().getResourceAsStream(cls.getName().replace('.', '/') + ".class")) {
            assert in != null : "missing class resource for " + cls.getName();
            return in.readAllBytes();
        }
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.offset." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }
}
