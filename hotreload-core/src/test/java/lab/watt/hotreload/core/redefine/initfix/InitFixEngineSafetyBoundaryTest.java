package lab.watt.hotreload.core.redefine.initfix;

import lab.watt.hotreload.core.redefine.TestClassCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * InitFix 安全边界（fail-closed）测试：
 * <ul>
 *   <li>遮蔽祖先同名字段的新增字段即使初值按位零也不走 T0 零值放行（必须切片/拒绝）；</li>
 *   <li>新增字段写了非零初值但切片无法表达/提取失败时，整类不得重定义（不能静默零值）；</li>
 *   <li>参数回溯：源字段非 final 时必须 private 且 Nest 内无第二处写入证明，否则拒绝；final 正常放行。</li>
 * </ul>
 */
class InitFixEngineSafetyBoundaryTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // 1) 遮蔽祖先同名字段的新增字段：零初值时也不得 T0 放行
    // ------------------------------------------------------------------

    @Test
    void shadowedAncestorFieldNeverT0EvenWhenZeroValued() throws Exception {
        String pkg = uniquePackage("shadowzero");
        String host = pkg + ".ShadowZero";
        // v1 父类声明同名实例字段 value（package-private，避免双 public 类同文件编译错误）；
        // v2 子类遮蔽新增 value 且初值 0（按位零）
        String v1 = "package " + pkg + ";\n\n"
                + "class Parent {\n"
                + "    public int value = 1;\n"
                + "}\n"
                + "public class " + simpleName(host) + " extends Parent {\n"
                + "    public " + simpleName(host) + "() {}\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "class Parent {\n"
                + "    public int value = 1;\n"
                + "}\n"
                + "public class " + simpleName(host) + " extends Parent {\n"
                + "    public int value = 0;\n"
                + "    public " + simpleName(host) + "() {}\n"
                + "}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("shadowzero"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            // 新增字段 value 遮蔽父类同名实例字段，初值按位零
            InitFixPlan plan = InitFixEngine.analyze(host, oldClass, Set.of(), v2Bytes(compiler, host),
                    oldClass.getClassLoader());
            InitFixFieldResult result = plan.results().get("value");
            assertNotNull(result, "遮蔽字段应在分析结果中");
            assertEquals(InitFixFieldResult.Status.SHADOWED_FIELD, result.status(),
                    "遮蔽祖先同名字段不得走 T0 零值放行，必须切片/拒绝");
            assertNull(result.slice(), "遮蔽字段不得有切片");
            assertTrue(InitFixEngine.ledger().snapshot(oldClass).stream()
                            .anyMatch(s -> s.contains("value") && s.contains("ANALYSIS_REJECTED")),
                    "遮蔽字段应记 ANALYSIS_REJECTED 台账");
        }
    }

    // ------------------------------------------------------------------
    // 2) 非零初值但切片无法表达/提取失败 → 整类不得重定义（fail-closed）
    // ------------------------------------------------------------------

    @Test
    void nonZeroInitialValueWithUnsliceableInitializerIsFailClosed() throws Exception {
        String pkg = uniquePackage("nonslice");
        String host = pkg + ".Unsliceable";
        String v1 = "package " + pkg + ";\n\npublic class Unsliceable {\n"
                + "    public Unsliceable() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class Unsliceable {\n"
                + "    private long computed = System.currentTimeMillis();\n"
                + "    public Unsliceable() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("nonslice"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            InitFixPlan plan = InitFixEngine.analyze(host, oldClass, Set.of(), v2Bytes(compiler, host),
                    oldClass.getClassLoader());
            InitFixFieldResult result = plan.results().get("computed");
            assertNotNull(result, "computed 字段应在分析结果中");
            assertEquals(InitFixFieldResult.Status.ANALYSIS_REJECTED, result.status(),
                    "非零初值且切片提取失败必须 fail-closed 拒绝");
            assertNull(result.slice(), "提取失败不得有切片");
            assertFalse(InitFixEngine.hasInstanceFieldWork(plan),
                    "fail-closed 不得生成实例字段补丁工作");
            assertTrue(InitFixEngine.ledger().snapshot(oldClass).stream()
                            .anyMatch(s -> s.contains("computed") && s.contains("ANALYSIS_REJECTED")),
                    "应记 ANALYSIS_REJECTED 台账");
        }
    }

    // ------------------------------------------------------------------
    // 3a) 参数回溯：源字段非 final、非 private → 拒绝
    // ------------------------------------------------------------------

    @Test
    void paramBacktrackRejectsNonFinalNonPrivateSourceField() throws Exception {
        String pkg = uniquePackage("backtracknonfinalpackage");
        String host = pkg + ".BackPackage";
        String v1 = "package " + pkg + ";\n\npublic class BackPackage {\n"
                + "    String secret;\n"
                + "    public BackPackage(String secret) { this.secret = secret; }\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class BackPackage {\n"
                + "    String secret;\n"
                + "    private String derived;\n"
                + "    public BackPackage(String secret) { this.secret = secret; this.derived = secret.trim(); }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("backtracknonfinalpackage"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            InitFixSliceExtractor.Analysis analysis = InitFixSliceExtractor.extractForField(
                    node, "derived", "Ljava/lang/String;", oldClass, oldClass.getClassLoader());
            assertFalse(analysis.ok(), "源字段非 final 非 private 时参数回溯必须拒绝");
            assertNotNull(analysis.reason());
        }
    }

    // ------------------------------------------------------------------
    // 3b) 参数回溯：源字段 private 但 Nest 内存在第二处写入 → 拒绝（fail-closed）
    // ------------------------------------------------------------------

    @Test
    void paramBacktrackRejectsPrivateFieldWithSecondNestWrite() throws Exception {
        String pkg = uniquePackage("backtracknestsecond");
        String host = pkg + ".BackNestSecond";
        String v1 = "package " + pkg + ";\n\npublic class BackNestSecond {\n"
                + "    private String secret;\n"
                + "    public BackNestSecond(String secret) { this.secret = secret; }\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class BackNestSecond {\n"
                + "    private String secret;\n"
                + "    private String derived;\n"
                + "    public BackNestSecond(String secret) { this.secret = secret; this.derived = secret.trim(); }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("backtracknestsecond"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            // 写入第二个 nestmate 字节到 v1 目录（loader 资源可见），并把其声明为 nest member
            writeNestMateWithSecondWrite(compiler, host, "secret", "Ljava/lang/String;");
            node.nestMembers = new java.util.ArrayList<>(java.util.List.of(node.name + "$Mate"));
            InitFixSliceExtractor.Analysis analysis = InitFixSliceExtractor.extractForField(
                    node, "derived", "Ljava/lang/String;", oldClass, oldClass.getClassLoader());
            assertFalse(analysis.ok(), "Nest 内存在第二处写入时 private 源字段不得被当作不可变");
            assertNotNull(analysis.reason());
        }
    }

    // ------------------------------------------------------------------
    // 3c) 参数回溯：源字段 final → 正常放行
    // ------------------------------------------------------------------

    @Test
    void paramBacktrackAcceptsFinalSourceField() throws Exception {
        String pkg = uniquePackage("backtrackfinal");
        String host = pkg + ".BackFinal";
        String v1 = "package " + pkg + ";\n\npublic class BackFinal {\n"
                + "    private final String raw;\n"
                + "    public BackFinal(String raw) { this.raw = raw; }\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class BackFinal {\n"
                + "    private final String raw;\n"
                + "    private String clean;\n"
                + "    public BackFinal(String raw) { this.raw = raw; this.clean = raw.trim(); }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("backtrackfinal"))) {
            compiler.compileV1(host, v1);
            Class<?> oldClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            InitFixSliceExtractor.Analysis analysis = InitFixSliceExtractor.extractForField(
                    node, "clean", "Ljava/lang/String;", oldClass, oldClass.getClassLoader());
            assertTrue(analysis.ok(), "final 源字段参数回溯应放行");
            assertNotNull(analysis.slice(), "final 源字段应生成切片");
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static byte[] v2Bytes(TestClassCompiler compiler, String host) throws Exception {
        return Files.readAllBytes(compiler.watchRoot().resolve(host.replace('.', '/') + ".class"));
    }

    private static ClassNode parse(TestClassCompiler compiler, String host) throws Exception {
        ClassNode node = new ClassNode();
        new org.objectweb.asm.ClassReader(v2Bytes(compiler, host)).accept(node, 0);
        return node;
    }

    /** 把一个对 host 字段做 PUTFIELD 的 nestmate 字节写入 v1 目录（loader 资源可见）。 */
    private static void writeNestMateWithSecondWrite(TestClassCompiler compiler, String host,
                                                     String fieldName, String descriptor) throws Exception {
        String internalName = host.replace('.', '/');
        String mateInternal = internalName + "$Mate";
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_FINAL | Opcodes.ACC_SYNTHETIC, mateInternal, null,
                "java/lang/Object", null);
        writer.visitNestHost(internalName);
        MethodVisitor mv = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "write" + fieldName, "(L" + internalName + ";)V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitLdcInsn(1);
        mv.visitFieldInsn(Opcodes.PUTFIELD, internalName, fieldName, descriptor);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(2, 1);
        mv.visitEnd();
        writer.visitEnd();
        Path v1Dir = compiler.watchRoot().getParent().resolve("v1-classes");
        Files.createDirectories(v1Dir);
        Files.write(v1Dir.resolve(mateInternal + ".class"), writer.toByteArray());
    }

    private static String simpleName(String host) {
        return host.substring(host.lastIndexOf('.') + 1);
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.initfix.safety." + base
                + Long.toHexString(System.nanoTime());
    }
}
