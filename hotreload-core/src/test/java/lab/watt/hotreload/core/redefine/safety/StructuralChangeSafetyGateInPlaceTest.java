package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.redefine.safety.SafetyCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 原地覆盖场景测试（安全门 + 两阶段旧字节识别）。
 *
 * <p>真实 IDE/Maven 重编译会原地覆盖 target/classes 同一 .class 文件，而现有 TestClassCompiler
 * 把 v1 放 v1-classes、v2 写单独 watchRoot，类加载器永远读旧字节。本测试模拟真实场景：
 * 类加载器指向 watchRoot，publishV1 后加载类（transform 缓存旧字节），再 publishV2 覆盖
 * 同一文件，验证安全门仍能识别旧结构，不因读到新字节而 diff 为空放行。</p>
 *
 * <p>核心验证：ClassDigestRegistry.oldBytesOf 返回的是 v1 原始字节（类加载时缓存的），
 * 而非从 resource 读到的 v2 新字节。</p>
 */
class StructuralChangeSafetyGateInPlaceTest {

    @TempDir
    Path tempDir;

    // 用例1：字段改类型——原地覆盖后仍识别旧结构，拒绝 FIELD_TYPE_CHANGED
    @Test
    void fieldTypeChangedRejectedAfterInPlaceOverwrite() throws Exception {
        String pkg = uniquePackage("inplace-fieldtype");
        String target = pkg + ".Target";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public int count = 1; }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public String count = \"1\"; }\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("inplace1"))) {
            compiler.compileV1(target, v1);
            compiler.publishV1(target);

            // 模拟真实场景：类加载器指向 watchRoot，类加载时 transform 缓存旧字节
            ClassDigestRegistry registry = new ClassDigestRegistry(List.of(compiler.watchRoot()));
            byte[] v1Bytes = Files.readAllBytes(
                    compiler.watchRoot().resolve(target.replace('.', '/') + ".class"));
            ProtectionDomain pd = new ProtectionDomain(
                    new CodeSource(compiler.watchRoot().toUri().toURL(), (java.security.cert.Certificate[]) null), null);
            // 用与目标类相同的 ClassLoader 调用 transform，使 oldBytes 缓存键匹配
            URLClassLoader urlLoader = new URLClassLoader(
                    new URL[]{compiler.watchRoot().toUri().toURL()},
                    TestClassCompiler.class.getClassLoader());
            registry.transform(urlLoader, target.replace('.', '/'), null, pd, v1Bytes);

            Class<?> targetClass = urlLoader.loadClass(target);

            // 原地覆盖：v2 写入同一 watchRoot
            compiler.publishV2(target, v2);

            // 验证 oldBytesOf 返回 v1 原始字节（非 v2 新字节）
            byte[] oldBytes = registry.oldBytesOf(targetClass);
            assertNotNull(oldBytes, "oldBytesOf 应返回缓存的旧字节");
            assertTrue(java.util.Arrays.equals(v1Bytes, oldBytes),
                    "oldBytesOf 应返回 v1 原始字节，而非 resource 读到的 v2 新字节");

            // 证明 watchRoot 现在确实是 v2 字节（原地覆盖生效）
            byte[] onDisk = Files.readAllBytes(
                    compiler.watchRoot().resolve(target.replace('.', '/') + ".class"));
            assertFalse(java.util.Arrays.equals(v1Bytes, onDisk),
                    "watchRoot 上的文件应已被 v2 覆盖");

            // 安全门应识别旧结构，拒绝字段改类型
            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(
                    Set.of(target), new Class<?>[]{targetClass}, registry);
            StructuralChangeSafetyGate.Decision decision = gate.check(
                    target, List.of(targetClass), onDisk);
            assertFalse(decision.allowed(), "字段改类型应拒绝");
            assertEquals(SafetyCode.FIELD_TYPE_CHANGED, decision.code());
        }
    }

    // 用例2：删除方法有读者——原地覆盖后仍识别旧结构，拒绝 DELETED_MEMBER_READERS
    @Test
    void deletedMethodWithReaderRejectedAfterInPlaceOverwrite() throws Exception {
        String pkg = uniquePackage("inplace-deleted");
        String target = pkg + ".Target";
        String reader = pkg + ".Reader";
        String v1 = "package " + pkg + ";\n"
                + "public class Target { public String value() { return \"v1\"; } }\n"
                + "class Reader { String read(Target t) { return t.value(); } }\n";
        String v2 = "package " + pkg + ";\n"
                + "public class Target { public String other() { return \"v2\"; } }\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("inplace2"))) {
            compiler.compileV1(target, v1);
            compiler.publishV1(target);

            ClassDigestRegistry registry = new ClassDigestRegistry(List.of(compiler.watchRoot()));
            ProtectionDomain pd = new ProtectionDomain(
                    new CodeSource(compiler.watchRoot().toUri().toURL(), (java.security.cert.Certificate[]) null), null);
            URLClassLoader urlLoader = new URLClassLoader(
                    new URL[]{compiler.watchRoot().toUri().toURL()},
                    TestClassCompiler.class.getClassLoader());
            // 缓存 Target 和 Reader 的 v1 旧字节
            byte[] targetV1 = Files.readAllBytes(
                    compiler.watchRoot().resolve(target.replace('.', '/') + ".class"));
            byte[] readerV1 = Files.readAllBytes(
                    compiler.watchRoot().resolve(reader.replace('.', '/') + ".class"));
            registry.transform(urlLoader, target.replace('.', '/'), null, pd, targetV1);
            registry.transform(urlLoader, reader.replace('.', '/'), null, pd, readerV1);

            Class<?> targetClass = urlLoader.loadClass(target);
            Class<?> readerClass = urlLoader.loadClass(reader);

            // 原地覆盖 Target（Reader 不变）
            compiler.publishV2(target, v2);

            StructuralChangeSafetyGate gate = new StructuralChangeSafetyGate(
                    Set.of(target), new Class<?>[]{targetClass, readerClass}, registry);
            byte[] newBytes = Files.readAllBytes(
                    compiler.watchRoot().resolve(target.replace('.', '/') + ".class"));
            StructuralChangeSafetyGate.Decision decision = gate.check(
                    target, List.of(targetClass), newBytes);
            assertFalse(decision.allowed(), "删除方法有读者应拒绝");
            assertEquals(SafetyCode.DELETED_MEMBER_READERS, decision.code());
        }
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.inplace." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }
}