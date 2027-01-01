package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.instrument.ClassDefinition;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 类路径覆盖目录（hotreload.extra-classpath）测试：
 * 已加载类来自一个目录（模拟 jar/fat-jar 原始 classpath），覆盖目录存在同名 .class 时
 * 优先使用覆盖目录字节进行重定义；无覆盖目录时行为与现状一致（未变跳过）。
 */
class ClassRedefinitionEngineOverrideTest {

    @TempDir
    Path tempDir;

    @Test
    void overrideBytesPreferredForRedefinition() throws Exception {
        String pkg = uniquePackage("override-prefer");
        String host = pkg + ".OverrideTarget";
        String v1 = source(pkg, "v1");
        String v2 = source(pkg, "v2");

        Path loadDir = Files.createDirectories(tempDir.resolve("load"));
        Path overrideDir = Files.createDirectories(tempDir.resolve("override"));
        compile(host, v1, loadDir);
        byte[] v1Bytes = Files.readAllBytes(loadDir.resolve(relativeClass(host)));
        compile(host, v2, overrideDir);
        byte[] v2Bytes = Files.readAllBytes(overrideDir.resolve(relativeClass(host)));

        Class<?> hostClass = load(host, loadDir);
        ProtectionDomain protectionDomain = domainOf(loadDir);

        FakeInstrumentation fake = new FakeInstrumentation(hostClass);
        ClassRedefinitionEngine engine =
                new ClassRedefinitionEngine(fake.proxy(), List.of(loadDir), List.of(overrideDir));
        // 模拟 JVM 在类加载时回调 transformer，建立"已加载"基线（来自原始 classpath）
        fake.fireTransform(hostClass.getClassLoader(), host.replace('.', '/'), null, protectionDomain, v1Bytes);

        // watch 根与 override 根都有同名 .class：应优先使用 override 字节重定义
        RedefinitionResult result = engine.redefine(List.of(host));
        assertEquals(List.of(hostClass), result.redefined(), "override 字节应被提交重定义");
        assertEquals(1, fake.definitions().size());
        assertArrayEquals(v2Bytes, fake.definitions().get(0).getDefinitionClassFile(),
                "提交给 JVM 的应是 override 目录字节");

        // override 字节未变：基于重定义后摘要跳过
        RedefinitionResult unchanged = engine.redefine(List.of(host));
        assertTrue(unchanged.redefined().isEmpty(), "override 字节未变应跳过重定义");
        assertEquals(1, fake.definitions().size(), "未变时不得再次提交 redefine");
    }

    @Test
    void noOverrideUsesWatchRootBytesAndSkipsUnchanged() throws Exception {
        String pkg = uniquePackage("override-none");
        String host = pkg + ".OverrideTarget";
        String v1 = source(pkg, "v1");

        Path loadDir = Files.createDirectories(tempDir.resolve("load"));
        compile(host, v1, loadDir);
        byte[] v1Bytes = Files.readAllBytes(loadDir.resolve(relativeClass(host)));

        Class<?> hostClass = load(host, loadDir);
        ProtectionDomain protectionDomain = domainOf(loadDir);

        // 无 override 根：行为与现状一致
        FakeInstrumentation fake = new FakeInstrumentation(hostClass);
        ClassRedefinitionEngine engine =
                new ClassRedefinitionEngine(fake.proxy(), List.of(loadDir), List.of());
        fake.fireTransform(hostClass.getClassLoader(), host.replace('.', '/'), null, protectionDomain, v1Bytes);

        // 字节未变：跳过，不触发 redefine
        RedefinitionResult unchanged = engine.redefine(List.of(host));
        assertTrue(unchanged.redefined().isEmpty(), "无 override 且字节未变应跳过");
        assertTrue(fake.definitions().isEmpty(), "无 override 且字节未变不得调用 redefineClasses");
    }

    @Test
    void registryReadsOverrideBytesPreferentially() throws Exception {
        String pkg = uniquePackage("registry-override");
        String host = pkg + ".OverrideTarget";
        String v1 = source(pkg, "v1");
        String v2 = source(pkg, "v2");

        Path loadDir = Files.createDirectories(tempDir.resolve("load"));
        Path overrideDir = Files.createDirectories(tempDir.resolve("override"));
        compile(host, v1, loadDir);
        compile(host, v2, overrideDir);
        byte[] overrideBytes = Files.readAllBytes(overrideDir.resolve(relativeClass(host)));

        // 摘要缓存读取 override 目录字节优先：覆盖目录存在同名 .class 时返回覆盖字节
        ClassDigestRegistry registry =
                new ClassDigestRegistry(List.of(loadDir), List.of(overrideDir));
        assertArrayEquals(overrideBytes, registry.overrideBytesOf(host),
                "overrideBytesOf 应优先返回覆盖目录字节");

        // 无 override 根时返回 null，由调用方回退 watch 根 / resource
        ClassDigestRegistry noOverride = new ClassDigestRegistry(List.of(loadDir), List.of());
        assertTrue(noOverride.overrideBytesOf(host) == null,
                "无 override 根时 overrideBytesOf 返回 null");

        // 传入内部名（'/' 分隔）也应能定位覆盖目录字节
        assertArrayEquals(overrideBytes, registry.overrideBytesOf(host.replace('.', '/')),
                "overrideBytesOf 应兼容内部名形式");
    }

    // ------------------------------------------------------------------
    // 编译 / 加载辅助
    // ------------------------------------------------------------------

    private static void compile(String className, String source, Path outputDir) throws Exception {
        Path sourceRoot = outputDir.resolveSibling("src-" + className.hashCode());
        Path sourceFile = sourceRoot.resolve(className.replace('.', '/') + ".java");
        Files.createDirectories(sourceFile.getParent());
        Files.writeString(sourceFile, source, StandardCharsets.UTF_8);
        Files.createDirectories(outputDir);

        javax.tools.JavaCompiler compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK JavaCompiler is unavailable");
        }
        String classpath = System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path"));
        javax.tools.DiagnosticCollector<javax.tools.JavaFileObject> diagnostics =
                new javax.tools.DiagnosticCollector<>();
        try (javax.tools.StandardJavaFileManager fileManager =
                     compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Iterable<? extends javax.tools.JavaFileObject> units =
                    fileManager.getJavaFileObjects(sourceFile.toFile());
            List<String> options = List.of(
                    "-d", outputDir.toString(),
                    "-classpath", classpath,
                    "-encoding", "UTF-8");
            Boolean ok = compiler.getTask(null, fileManager, diagnostics, options, null, units).call();
            if (!Boolean.TRUE.equals(ok)) {
                String messages = diagnostics.getDiagnostics().stream()
                        .filter(d -> d.getKind() == javax.tools.Diagnostic.Kind.ERROR)
                        .map(javax.tools.Diagnostic::toString)
                        .collect(java.util.stream.Collectors.joining(System.lineSeparator()));
                throw new IllegalStateException("compilation failed for " + className + ":" + System.lineSeparator()
                        + messages);
            }
        }
    }

    private static Class<?> load(String className, Path loadDir) throws Exception {
        java.net.URLClassLoader loader = new java.net.URLClassLoader(
                new java.net.URL[]{loadDir.toUri().toURL()},
                ClassRedefinitionEngineOverrideTest.class.getClassLoader());
        return loader.loadClass(className);
    }

    private static String relativeClass(String className) {
        return className.replace('.', '/') + ".class";
    }

    private static ProtectionDomain domainOf(Path dir) throws Exception {
        CodeSource codeSource = new CodeSource(dir.toUri().toURL(), (Certificate[]) null);
        return new ProtectionDomain(codeSource, null);
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.override." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }

    private static String source(String pkg, String value) {
        return "package " + pkg + ";\n\n"
                + "public class OverrideTarget {\n"
                + "    public String value() {\n"
                + "        return \"" + value + "\";\n"
                + "    }\n"
                + "}\n";
    }
}
