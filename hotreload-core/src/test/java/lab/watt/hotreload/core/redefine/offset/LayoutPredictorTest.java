package lab.watt.hotreload.core.redefine.offset;

import lab.watt.hotreload.core.redefine.TestClassCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LayoutPredictor} 单测：偏移漂移预测 + 临时加载不执行 {@code <clinit>}。
 */
class LayoutPredictorTest {

    @TempDir
    Path tempDir;

    /** 多级继承：父类新增字段导致子孙偏移漂移。 */
    @Test
    void predictsDrift() throws Exception {
        String pkg = uniquePackage("predict");
        String root = pkg + ".Root";
        String v1 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; }\n"
                + "class Mid extends Root { public int mid = 2; }\n"
                + "class Leaf extends Mid { public int leaf = 3; }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Root { public int base = 1; public int extra = 9; }\n"
                + "class Mid extends Root { public int mid = 2; }\n"
                + "class Leaf extends Mid { public int leaf = 3; }\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("predict"))) {
            c.compileV1(root, v1);
            Class<?> rootClass = c.loadV1(root);
            Class<?> midClass = c.loadV1(pkg + ".Mid");
            Class<?> leafClass = c.loadV1(pkg + ".Leaf");
            Map<String, byte[]> loadedBytes = new LinkedHashMap<>();
            loadedBytes.put(rootClass.getName().replace('.', '/'), readClass(rootClass));
            loadedBytes.put(midClass.getName().replace('.', '/'), readClass(midClass));
            loadedBytes.put(leafClass.getName().replace('.', '/'), readClass(leafClass));

            c.publishV2(root, v2);
            byte[] newRootBytes = Files.readAllBytes(c.watchRoot().resolve(pkg.replace('.', '/') + "/Root.class"));

            LayoutPredictor.Prediction p = LayoutPredictor.predict(
                    root.replace('.', '/'), newRootBytes, loadedBytes,
                    new Class<?>[]{rootClass, midClass, leafClass});
            assertTrue(p.success(), "预测应成功: " + p.reason());
            assertTrue(p.driftedFields().contains("extra"), "新增字段 extra 应漂移: " + p.driftedFields());
            assertTrue(p.driftedFields().contains("mid"), "中间类 Mid 字段偏移应随父类布局漂移: " + p.driftedFields());
            assertTrue(p.driftedFields().contains("leaf"), "叶子类 Leaf 字段偏移应多级漂移: " + p.driftedFields());
            assertTrue(p.driftedFieldOwners().getOrDefault("leaf", "").endsWith("/Leaf"),
                    "leaf 漂移归属 Leaf 声明类: " + p.driftedFieldOwners());
            assertFalse(p.driftedFields().isEmpty(), "应存在漂移字段");
        }
    }

    /** 临时 ClassLoader 加载类不执行 {@code <clinit>}（用 Unsafe 读静态字段避免初始化）。 */
    @Test
    void ephemeralClassLoaderDoesNotRunClinit() throws Exception {
        String pkg = uniquePackage("clinit");
        String target = pkg + ".InitCounter";
        String src = "package " + pkg + ";\n"
                + "public class InitCounter {\n"
                + "  public static int COUNT = 0;\n"
                + "  public int value;\n"
                + "  static { COUNT++; }\n"
                + "}\n";
        try (TestClassCompiler c = new TestClassCompiler(tempDir.resolve("clinit"))) {
            c.compileV1(target, src);
            Class<?> cls = c.loadV1(target);
            byte[] bytes = readClass(cls);
            Map<String, byte[]> byteMap = new LinkedHashMap<>();
            byteMap.put(cls.getName().replace('.', '/'), bytes);
            EphemeralClassLoader loader = new EphemeralClassLoader(c.getClass().getClassLoader(), byteMap);
            Class<?> loaded = loader.loadClass(cls.getName());
            // 用 Unsafe 读静态字段（不触发 <clinit>）
            Object unsafe = getUnsafe();
            Field countField = loaded.getField("COUNT");
            java.lang.reflect.Method staticFieldBase = unsafe.getClass().getMethod("staticFieldBase", Field.class);
            java.lang.reflect.Method staticFieldOffset = unsafe.getClass().getMethod("staticFieldOffset", Field.class);
            java.lang.reflect.Method getInt = unsafe.getClass().getMethod("getInt", Object.class, long.class);
            Object base = staticFieldBase.invoke(unsafe, countField);
            long offset = ((Number) staticFieldOffset.invoke(unsafe, countField)).longValue();
            int value = (int) getInt.invoke(unsafe, base, offset);
            assertEquals(0, value, "临时加载不应执行 <clinit>，COUNT 应为 0");
        }
    }

    private static Object getUnsafe() throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        return theUnsafe.get(null);
    }

    private static byte[] readClass(Class<?> cls) throws Exception {
        try (var in = cls.getClassLoader().getResourceAsStream(cls.getName().replace('.', '/') + ".class")) {
            return in.readAllBytes();
        }
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.offset." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }
}
