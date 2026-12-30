package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.instrument.ClassDefinition;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ClassRedefinitionEngine} 的字节码摘要基线测试：
 * 类加载时记录的基线可跳过内容未变的类，成功重定义后更新基线，
 * 失败或外部重定义后忘记基线使下次变更仍会重新提交。
 */
class ClassRedefinitionEngineDigestTest {

    @TempDir
    Path tempDir;

    @Test
    void skipsUnchangedClassFromLoadBaselineAndExternalRedefinitionForgetsIt() throws Exception {
        String pkg = uniquePackage("digest-skip");
        String host = pkg + ".DigestTarget";
        String v1 = source(pkg, "v1");
        String v2 = source(pkg, "v2");
        String v3 = source(pkg, "v3");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("digest-skip"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            compiler.publishV1(host);
            Path classFile = classFile(compiler.watchRoot(), host);
            byte[] v1Bytes = Files.readAllBytes(classFile);

            FakeInstrumentation fake = new FakeInstrumentation(hostClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
            ProtectionDomain protectionDomain = watchRootDomain(compiler.watchRoot());
            // 模拟 JVM 在类加载时回调 transformer，建立"已加载"基线
            fake.fireTransform(hostClass.getClassLoader(), host.replace('.', '/'), null, protectionDomain, v1Bytes);

            // 整模块重编译把相同字节重新写到 watch 根目录：应跳过，不触发 redefine
            Files.write(classFile, v1Bytes);
            RedefinitionResult unchanged = engine.redefine(List.of(host));
            assertTrue(unchanged.redefined().isEmpty(), "字节码未变时应跳过重定义");
            assertTrue(fake.definitions().isEmpty(), "字节码未变时不得调用 redefineClasses");

            // 字节码变化：正常重定义并更新摘要
            compiler.publishV2(host, v2);
            byte[] v2Bytes = Files.readAllBytes(classFile);
            RedefinitionResult changed = engine.redefine(List.of(host));
            assertEquals(List.of(hostClass), changed.redefined());
            assertEquals(1, fake.definitions().size());
            assertArrayEquals(v2Bytes, fake.definitions().get(0).getDefinitionClassFile());

            // 再次整模块重编译写回同样的 v2 字节：基于重定义后的摘要跳过
            Files.write(classFile, v2Bytes);
            RedefinitionResult rebuilt = engine.redefine(List.of(host));
            assertTrue(rebuilt.redefined().isEmpty(), "重定义后相同字节应跳过");
            assertEquals(1, fake.definitions().size());

            // 外部重定义（如调试器）回调 transformer：忘记摘要，即使文件回到上次基线字节也要重新提交
            compiler.publishV2(host, v3);
            byte[] v3Bytes = Files.readAllBytes(classFile);
            fake.fireTransform(hostClass.getClassLoader(), host.replace('.', '/'), hostClass,
                    protectionDomain, v3Bytes);
            Files.write(classFile, v2Bytes);
            RedefinitionResult afterExternal = engine.redefine(List.of(host));
            assertEquals(List.of(hostClass), afterExternal.redefined(), "外部重定义后不得按旧摘要跳过");
            assertEquals(2, fake.definitions().size());
            assertArrayEquals(v2Bytes, fake.definitions().get(1).getDefinitionClassFile());
        }
    }

    @Test
    void failedRedefinitionForgetsBaseline() throws Exception {
        String pkg = uniquePackage("digest-fail");
        String host = pkg + ".DigestTarget";
        String v1 = source(pkg, "v1");
        String v2 = source(pkg, "v2");

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("digest-fail"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            compiler.publishV1(host);
            Path classFile = classFile(compiler.watchRoot(), host);
            byte[] v1Bytes = Files.readAllBytes(classFile);

            FakeInstrumentation fake = new FakeInstrumentation(hostClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
            fake.fireTransform(hostClass.getClassLoader(), host.replace('.', '/'), null,
                    watchRootDomain(compiler.watchRoot()), v1Bytes);

            compiler.publishV2(host, v2);
            fake.redefineThrows(true);
            RedefinitionResult failed = engine.redefine(List.of(host));
            assertTrue(failed.redefined().isEmpty());
            assertFalse(failed.failed().isEmpty(), "重定义被拒绝时应记录失败");

            // 失败后基线已忘记：文件恢复为最初 v1 字节仍会重新提交
            Files.write(classFile, v1Bytes);
            fake.redefineThrows(false);
            RedefinitionResult retried = engine.redefine(List.of(host));
            assertEquals(List.of(hostClass), retried.redefined());
            assertEquals(1, fake.definitions().size());
            assertArrayEquals(v1Bytes, fake.definitions().get(0).getDefinitionClassFile());
        }
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.digest." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }

    private static String source(String pkg, String value) {
        return "package " + pkg + ";\n\n"
                + "public class DigestTarget {\n"
                + "    public String value() {\n"
                + "        return \"" + value + "\";\n"
                + "    }\n"
                + "}\n";
    }

    private static Path classFile(Path root, String className) {
        return root.resolve(className.replace('.', '/') + ".class");
    }

    private static ProtectionDomain watchRootDomain(Path root) throws Exception {
        CodeSource codeSource = new CodeSource(root.toUri().toURL(), (Certificate[]) null);
        return new ProtectionDomain(codeSource, null);
    }
}
