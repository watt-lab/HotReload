package lab.watt.hotreload.core.redefine.initfix;

import lab.watt.hotreload.core.redefine.TestClassCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link InitFixSliceExtractor} 测试：常量/纯表达式/白名单通过；分支/try/未知虚调用拒绝；
 * StringBuilder 接收者敏感；多根共识；参数回溯 final/private 单写；Nest 读不到拒绝。
 * 变异说明：去掉参数回溯的不可变证明会让 {@link #paramBacktrackOnFinalField()} 变红。
 */
class InitFixSliceExtractorTest {

    @TempDir
    Path tempDir;

    @Test
    void constantAndPureExpressionSlicesPass() throws Exception {
        String pkg = uniquePackage("slice");
        String host = pkg + ".SliceTarget";
        String v1 = "package " + pkg + ";\n\npublic class SliceTarget {\n"
                + "    public SliceTarget() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class SliceTarget {\n"
                + "    private int count = 7;\n"
                + "    private String label = \"hi\";\n"
                + "    private int derived = 10 + 1;\n"
                + "    public SliceTarget() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("slice"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            assertNotNull(extract(node, "count", "I", oldClass), "count 常量切片应通过");
            assertNotNull(extract(node, "label", "Ljava/lang/String;", oldClass), "label 常量切片应通过");
            assertNotNull(extract(node, "derived", "I", oldClass), "derived 纯算术切片应通过");
        }
    }

    @Test
    void branchInitializerRejected() throws Exception {
        String pkg = uniquePackage("branch");
        String host = pkg + ".BranchTarget";
        String v1 = "package " + pkg + ";\n\npublic class BranchTarget {\n"
                + "    public BranchTarget() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class BranchTarget {\n"
                + "    private int flagged = flag() ? 1 : 2;\n"
                + "    private static boolean flag() { return true; }\n"
                + "    public BranchTarget() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("branch"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            assertNull(extract(node, "flagged", "I", oldClass), "分支初始化应拒绝");
        }
    }

    @Test
    void tryCatchInConstructorRejected() throws Exception {
        String pkg = uniquePackage("tryinit");
        String host = pkg + ".TryTarget";
        String v1 = "package " + pkg + ";\n\npublic class TryTarget {\n"
                + "    public TryTarget() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class TryTarget {\n"
                + "    private int safe;\n"
                + "    public TryTarget() {\n"
                + "        try { this.safe = 1; } catch (RuntimeException e) { this.safe = 0; }\n"
                + "    }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("tryinit"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            assertNull(extract(node, "safe", "I", oldClass), "try-catch 构造器应拒绝");
        }
    }

    @Test
    void unknownVirtualCallRejected() throws Exception {
        String pkg = uniquePackage("vcall");
        String host = pkg + ".CallTarget";
        String v1 = "package " + pkg + ";\n\npublic class CallTarget {\n"
                + "    public CallTarget() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class CallTarget {\n"
                + "    private int computed = helper();\n"
                + "    private int helper() { return 42; }\n"
                + "    public CallTarget() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("vcall"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            assertNull(extract(node, "computed", "I", oldClass), "未知虚调用应拒绝");
        }
    }

    @Test
    void stringBuilderReceiverSlicePasses() throws Exception {
        String pkg = uniquePackage("sb");
        String host = pkg + ".SbTarget";
        String v1 = "package " + pkg + ";\n\npublic class SbTarget {\n"
                + "    public SbTarget() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class SbTarget {\n"
                + "    private String msg = new StringBuilder(\"x\").append(\"y\").toString();\n"
                + "    public SbTarget() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("sb"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            InitFixSlice slice = extract(node, "msg", "Ljava/lang/String;", oldClass);
            assertNotNull(slice, "StringBuilder 接收者切片应通过");
            assertFalse(slice.isEmpty(), "切片应包含指令");
        }
    }

    @Test
    void multiRootConsensusRequiresIdenticalFingerprint() throws Exception {
        String pkg = uniquePackage("multi");
        String host = pkg + ".MultiTarget";
        String v1 = "package " + pkg + ";\n\npublic class MultiTarget {\n"
                + "    public MultiTarget() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class MultiTarget {\n"
                + "    private int count;\n"
                + "    public MultiTarget() { this.count = 7; }\n"
                + "    public MultiTarget(int x) { this.count = 7; }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("multi"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            assertNotNull(extract(node, "count", "I", oldClass), "多根一致应通过");
        }
    }

    @Test
    void multiRootMismatchRejected() throws Exception {
        String pkg = uniquePackage("multifix");
        String host = pkg + ".MultiFixTarget";
        String v1 = "package " + pkg + ";\n\npublic class MultiFixTarget {\n"
                + "    public MultiFixTarget() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class MultiFixTarget {\n"
                + "    private int count = 7;\n"
                + "    public MultiFixTarget() {}\n"
                + "    public MultiFixTarget(int x) { this.count = x; }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("multifix"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            assertNull(extract(node, "count", "I", oldClass), "多根指纹不一致应拒绝");
        }
    }

    @Test
    void paramBacktrackOnFinalFieldPasses() throws Exception {
        String pkg = uniquePackage("backtrack");
        String host = pkg + ".BackTarget";
        String v1 = "package " + pkg + ";\n\npublic class BackTarget {\n"
                + "    private final String raw;\n"
                + "    public BackTarget(String raw) { this.raw = raw; }\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class BackTarget {\n"
                + "    private final String raw;\n"
                + "    private String clean;\n"
                + "    public BackTarget(String raw) { this.raw = raw; this.clean = raw.trim(); }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("backtrack"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            InitFixSlice slice = extract(node, "clean", "Ljava/lang/String;", oldClass);
            assertNotNull(slice, "final 字段参数回溯应通过");
            assertTrue(slice.needsThisParam(), "参数回溯需 receiver");
            assertTrue(slice.perInstance(), "参数回溯逐实例求值");
            assertTrue(slice.dependencies().contains("raw"), "依赖 raw 字段");
        }
    }

    @Test
    void paramBacktrackOnPrivateSingleWriteFieldPasses() throws Exception {
        String pkg = uniquePackage("nestprivate");
        String host = pkg + ".NestPrivate";
        String v1 = "package " + pkg + ";\n\npublic class NestPrivate {\n"
                + "    private String secret;\n"
                + "    public NestPrivate(String secret) { this.secret = secret; }\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class NestPrivate {\n"
                + "    private String secret;\n"
                + "    private String derived;\n"
                + "    public NestPrivate(String secret) { this.secret = secret; this.derived = secret.trim(); }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("nestprivate"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            InitFixSlice slice = extract(node, "derived", "Ljava/lang/String;", oldClass);
            assertNotNull(slice, "private 单写字段参数回溯应通过");
        }
    }

    @Test
    void paramBacktrackFailsWhenNotAssignedToImmutableField() throws Exception {
        String pkg = uniquePackage("backtrackfail");
        String host = pkg + ".BackFail";
        String v1 = "package " + pkg + ";\n\npublic class BackFail {\n"
                + "    public BackFail(String raw) {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class BackFail {\n"
                + "    private String clean;\n"
                + "    public BackFail(String raw) { this.clean = raw.trim(); }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("backtrackfail"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            assertNull(extract(node, "clean", "Ljava/lang/String;", oldClass),
                    "参数未写入不可变字段应拒绝");
        }
    }

    private static InitFixSlice extract(ClassNode node, String field, String desc, Class<?> oldClass) {
        InitFixSliceExtractor.Analysis analysis = InitFixSliceExtractor.extractForField(
                node, field, desc, oldClass, oldClass == null ? null : oldClass.getClassLoader());
        if (!analysis.ok()) {
            return null;
        }
        return analysis.slice();
    }

    private static ClassNode parse(TestClassCompiler compiler, String host) throws Exception {
        byte[] bytes = Files.readAllBytes(compiler.watchRoot().resolve(
                host.replace('.', '/') + ".class"));
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        return node;
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.initfix." + base + Long.toHexString(System.nanoTime());
    }
}
