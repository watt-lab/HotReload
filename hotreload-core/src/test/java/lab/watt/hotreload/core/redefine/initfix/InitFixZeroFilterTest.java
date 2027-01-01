package lab.watt.hotreload.core.redefine.initfix;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link InitFixZeroFilter} 测试：按位零值判定（含 -0.0/NaN 排除）、T0 判定、遮蔽不 T0。
 * 变异说明：去掉 {@code isBitZero} 中的按位判定（例如 float 直接 equals 0.0f）会导致
 * {@code -0.0f/NaN} 被误判为 T0，本测试变红。
 */
class InitFixZeroFilterTest {

    @Test
    void bitZeroForPrimitivesExcludesNegativeZeroAndNaN() {
        assertTrue(InitFixZeroFilter.isBitZero(0, "I"));
        assertTrue(InitFixZeroFilter.isBitZero(0L, "J"));
        assertTrue(InitFixZeroFilter.isBitZero(false, "Z"));
        assertTrue(InitFixZeroFilter.isBitZero(0, "C"));
        assertTrue(InitFixZeroFilter.isBitZero(0, "B"));
        assertTrue(InitFixZeroFilter.isBitZero(0, "S"));
        // 浮点：-0.0 与 NaN 按位非零，不算 T0
        assertFalse(InitFixZeroFilter.isBitZero(-0.0f, "F"));
        assertFalse(InitFixZeroFilter.isBitZero(Float.NaN, "F"));
        assertFalse(InitFixZeroFilter.isBitZero(-0.0d, "D"));
        assertFalse(InitFixZeroFilter.isBitZero(Double.NaN, "D"));
        assertTrue(InitFixZeroFilter.isBitZero(0.0f, "F"));
        assertTrue(InitFixZeroFilter.isBitZero(0.0d, "D"));
        // 引用：null 算零值
        assertTrue(InitFixZeroFilter.isBitZero(null, "Ljava/lang/String;"));
        assertFalse(InitFixZeroFilter.isBitZero("x", "Ljava/lang/String;"));
    }

    @Test
    void zeroEquivalentRequiresNoWriteOrBitZeroConstant() {
        // 无 ConstantValue 且未写入 → 默认零值
        assertTrue(InitFixZeroFilter.isZeroEquivalent("I", null, false));
        // 写入但初值为常量 0 → T0
        assertTrue(InitFixZeroFilter.isZeroEquivalent("I", 0, true));
        // 写入且初值非零 → 非 T0
        assertFalse(InitFixZeroFilter.isZeroEquivalent("I", 7, true));
        // 写入但无常量值 → 非 T0（需切片）
        assertFalse(InitFixZeroFilter.isZeroEquivalent("I", null, true));
    }

    @Test
    void shadowsAncestorFieldDetectedViaReflection() throws Exception {
        String pkg = "lab.watt.hotreload.generated.initfix.zero" + System.nanoTime();
        String parent = pkg + ".Parent";
        String child = pkg + ".Child";
        String source = "package " + pkg + ";\n\n"
                + "public class Parent {\n"
                + "    public int value = 1;\n"
                + "}\n"
                + "public class Child extends Parent {\n"
                + "    public int value = 2;\n"
                + "}\n";
        Path dir = Files.createTempDirectory("zero");
        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                try {
                    Path file = dir.resolve(name.replace('.', '/') + ".class");
                    if (Files.exists(file)) {
                        byte[] bytes = Files.readAllBytes(file);
                        return defineClass(name, bytes, 0, bytes.length);
                    }
                } catch (IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
                return super.findClass(name);
            }
        };
        compileTwoClasses(dir, pkg, source);
        Class<?> childClass = loader.loadClass(child);
        assertTrue(InitFixZeroFilter.shadowsAncestorField(childClass, "value"));
        assertFalse(InitFixZeroFilter.shadowsAncestorField(childClass, "notAField"));
    }

    private static void compileTwoClasses(Path dir, String pkg, String source) throws IOException {
        Path srcDir = dir.resolve("src");
        Files.createDirectories(srcDir.resolve(pkg.replace('.', '/')));
        // 源文件包含两个 public 类：分别落盘为 Parent.java / Child.java
        Files.writeString(srcDir.resolve(pkg.replace('.', '/') + "/Parent.java"),
                "package " + pkg + ";\n\npublic class Parent {\n    public int value = 1;\n}\n",
                StandardCharsets.UTF_8);
        Files.writeString(srcDir.resolve(pkg.replace('.', '/') + "/Child.java"),
                "package " + pkg + ";\n\npublic class Child extends Parent {\n    public int value = 2;\n}\n",
                StandardCharsets.UTF_8);
        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        compiler.run(null, null, null, "-d", dir.toString(),
                srcDir.resolve(pkg.replace('.', '/') + "/Parent.java").toString(),
                srcDir.resolve(pkg.replace('.', '/') + "/Child.java").toString());
    }
}
