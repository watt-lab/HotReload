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
 * 被 JVM 拒绝的类可重试测试（对齐 HotSwapAgent #688）：
 * 重定义被拒后旧类保留，摘要等状态必须被忘记，使同一字节码或修正后的字节码都能再次提交并成功；
 * 再次被拒时仍按失败处理，不污染后续重试。
 */
class ClassRedefinitionEngineRetryTest {

    @TempDir
    Path tempDir;

    @Test
    void rejectedRedefinitionCanBeRetriedWithFixedBytesAndRejectedAgainCleanly() throws Exception {
        String pkg = uniquePackage("retry-fix");
        String host = pkg + ".RetryTarget";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("retry-fix"))) {
            compiler.compileV1(host, source(pkg, "RetryTarget", "v1"));
            Class<?> hostClass = compiler.loadV1(host);
            compiler.publishV1(host);
            Path classFile = classFile(compiler.watchRoot(), host);
            byte[] v1Bytes = Files.readAllBytes(classFile);

            FakeInstrumentation fake = new FakeInstrumentation(hostClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
            fake.fireTransform(hostClass.getClassLoader(), host.replace('.', '/'), null,
                    watchRootDomain(compiler.watchRoot()), v1Bytes);

            // 第一次提交被 JVM 拒绝：旧类保留，不得记录为已应用
            compiler.publishV2(host, source(pkg, "RetryTarget", "v2-bad"));
            fake.redefineThrows(true);
            RedefinitionResult rejected = engine.redefine(List.of(host));
            assertTrue(rejected.redefined().isEmpty(), "被拒时不得记为已重定义");
            assertFalse(rejected.failed().isEmpty(), "被拒时应记录失败: " + rejected);
            assertTrue(fake.definitions().isEmpty(), "被拒时不应有已接受定义");

            // 修正字节码后重试：必须真正提交新字节并成功
            compiler.publishV2(host, source(pkg, "RetryTarget", "v3-fixed"));
            byte[] v3Bytes = Files.readAllBytes(classFile);
            fake.redefineThrows(false);
            RedefinitionResult retried = engine.redefine(List.of(host));
            assertEquals(List.of(hostClass), retried.redefined(), "修正字节码后重试应成功: " + retried);
            assertEquals(1, fake.definitions().size());
            ClassDefinition fixedDefinition = fake.definitions().get(0);
            assertArrayEquals(v3Bytes, fixedDefinition.getDefinitionClassFile(),
                    "重试提交的应是修正后的字节码");

            // 再次被拒：仍正常失败，且不把新字节误记为已应用
            compiler.publishV2(host, source(pkg, "RetryTarget", "v4-rejected"));
            fake.redefineThrows(true);
            RedefinitionResult rejectedAgain = engine.redefine(List.of(host));
            assertTrue(rejectedAgain.redefined().isEmpty(), "第二次被拒时不得记为已重定义");
            assertFalse(rejectedAgain.failed().isEmpty(), "第二次被拒仍应记录失败: " + rejectedAgain);
            assertEquals(1, fake.definitions().size(), "被拒的字节码不应被接受");

            // 第二次被拒后仍可再次修正并成功
            compiler.publishV2(host, source(pkg, "RetryTarget", "v5-fixed-again"));
            byte[] v5Bytes = Files.readAllBytes(classFile);
            fake.redefineThrows(false);
            RedefinitionResult retriedAgain = engine.redefine(List.of(host));
            assertEquals(List.of(hostClass), retriedAgain.redefined(),
                    "再次被拒后修正字节码仍应可重试成功: " + retriedAgain);
            assertEquals(2, fake.definitions().size());
            assertArrayEquals(v5Bytes, fake.definitions().get(1).getDefinitionClassFile());
        }
    }

    @Test
    void failedBytesAreRetriedEvenWhenBytesMatchTheRejectedSubmission() throws Exception {
        String pkg = uniquePackage("retry-same");
        String host = pkg + ".RetrySameTarget";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("retry-same"))) {
            compiler.compileV1(host, source(pkg, "RetrySameTarget", "v1"));
            Class<?> hostClass = compiler.loadV1(host);
            compiler.publishV1(host);
            Path classFile = classFile(compiler.watchRoot(), host);
            byte[] v1Bytes = Files.readAllBytes(classFile);

            FakeInstrumentation fake = new FakeInstrumentation(hostClass);
            ClassRedefinitionEngine engine =
                    new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));
            fake.fireTransform(hostClass.getClassLoader(), host.replace('.', '/'), null,
                    watchRootDomain(compiler.watchRoot()), v1Bytes);

            compiler.publishV2(host, source(pkg, "RetrySameTarget", "v2"));
            byte[] v2Bytes = Files.readAllBytes(classFile);

            // 首次提交失败（模拟 JVM 暂时性拒绝，如类正在转换/资源竞争）
            fake.redefineThrows(true);
            RedefinitionResult firstAttempt = engine.redefine(List.of(host));
            assertTrue(firstAttempt.redefined().isEmpty());
            assertFalse(firstAttempt.failed().isEmpty());
            assertTrue(fake.definitions().isEmpty());

            // 磁盘字节码未变（仍是上次被拒的 v2）：摘要不得残留为“已应用”，必须重新提交
            fake.redefineThrows(false);
            RedefinitionResult secondAttempt = engine.redefine(List.of(host));
            assertEquals(List.of(hostClass), secondAttempt.redefined(),
                    "上次被拒的字节码在磁盘未变时必须再次提交而不是被摘要跳过: " + secondAttempt);
            assertEquals(1, fake.definitions().size());
            assertArrayEquals(v2Bytes, fake.definitions().get(0).getDefinitionClassFile());

            // 成功记录摘要后，同样字节再次调用才应被跳过
            RedefinitionResult unchanged = engine.redefine(List.of(host));
            assertTrue(unchanged.redefined().isEmpty(), "成功重定义后相同字节应跳过");
            assertEquals(1, fake.definitions().size());
        }
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.retry." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }

    private static String source(String pkg, String simpleName, String value) {
        return "package " + pkg + ";\n\n"
                + "public class " + simpleName + " {\n"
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
