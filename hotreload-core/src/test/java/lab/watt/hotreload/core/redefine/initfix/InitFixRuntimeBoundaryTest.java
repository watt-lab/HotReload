package lab.watt.hotreload.core.redefine.initfix;

import lab.watt.hotreload.core.redefine.InstanceFieldInitSupport;
import lab.watt.hotreload.core.redefine.TestClassCompiler;
import lab.watt.hotreload.core.redefine.TrackedInstances;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 运行时边界测试：char 字段 / 台账重试 / LinkageError 熔断。
 */
class InitFixRuntimeBoundaryTest {

    @TempDir
    Path tempDir;

    @Test
    void charFieldWrittenCorrectly() throws Exception {
        String[] pk = uniqueHost("CharTarget");
        String pkg = pk[0];
        String host = pk[1];
        String sn = simpleName(host);
        String v1 = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private char c = 0;\n"
                + "    public " + sn + "() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private char c = 'A';\n"
                + "    public " + sn + "() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("boundary-char"))) {
            Class<?> targetClass = defineTracked(compiler, host, v1);
            Object instance = targetClass.getDeclaredConstructor().newInstance();
            assertTrue(TrackedInstances.hasTracked(targetClass));
            InitFixPlan plan = analyze(compiler, host, v2, targetClass, Set.of());
            assertTrue(InitFixEngine.hasInstanceFieldWork(plan), "c 字段应有实例字段补丁工作");
            InitFixRuntimeDriver.ApplySummary summary = InitFixEngine.apply(plan, targetClass);
            assertEquals(1, summary.outcomes().size());
            assertEquals(1, summary.outcomes().get(0).written(), "char 字段 c 应被写入");
            assertEquals(0, summary.outcomes().get(0).failed(), "char 字段不应有失败（之前因 CCE 恒跳过）");
            Field field = targetClass.getDeclaredField("c");
            field.setAccessible(true);
            char value = field.getChar(instance);
            assertEquals('A', value, "char 字段 c 应为 'A'");
        }
    }

    @Test
    void ledgerRetryReanalyzesRejectedField() throws Exception {
        String[] pk = uniqueHost("RetryTarget");
        String pkg = pk[0];
        String host = pk[1];
        String sn = simpleName(host);
        String v1 = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private int flagged;\n"
                + "    public " + sn + "() {}\n}\n";
        String v2a = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private int flagged = flag() ? 1 : 2;\n"
                + "    private static boolean flag() { return true; }\n"
                + "    public " + sn + "() {}\n}\n";
        String v2b = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private int flagged = 7;\n"
                + "    public " + sn + "() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("boundary-retry"))) {
            Class<?> targetClass = defineTracked(compiler, host, v1);
            Object instance = targetClass.getDeclaredConstructor().newInstance();
            assertTrue(TrackedInstances.hasTracked(targetClass));
            // 第一次：flagged 不在 oldFieldKeys → 当作新增字段分析，分支初始化器被拒记台账
            InitFixPlan plan1 = analyze(compiler, host, v2a, targetClass, Set.of());
            InitFixFieldResult flaggedResult = plan1.results().get("flagged");
            assertNotNull(flaggedResult, "flagged 字段应在分析结果中");
            assertEquals(InitFixFieldResult.Status.ANALYSIS_REJECTED, flaggedResult.status(),
                    "分支初始化器应被分析拒绝");
            assertTrue(InitFixEngine.ledger().snapshot(targetClass).stream()
                    .anyMatch(s -> s.contains("flagged") && s.contains("ANALYSIS_REJECTED")),
                    "台账应记录 flagged=ANALYSIS_REJECTED");
            // 第二次热更：flagged 已是旧字段（v2a→v2b），oldFieldKeys 含 flagged:I，
            // 验证台账重试走 pendingFor(currentFieldKeys) 而非被误判为新增字段
            InitFixPlan plan2 = analyze(compiler, host, v2b, targetClass, Set.of("flagged:I"));
            InitFixFieldResult flaggedResult2 = plan2.results().get("flagged");
            assertNotNull(flaggedResult2, "flagged 字段应在第二轮分析结果中");
            assertEquals(InitFixFieldResult.Status.PATCHED, flaggedResult2.status(),
                    "重新分析后 flagged 应为 PATCHED");
            assertTrue(InitFixEngine.hasInstanceFieldWork(plan2), "flagged 应有实例字段补丁工作");
            InitFixRuntimeDriver.ApplySummary summary = InitFixEngine.apply(plan2, targetClass);
            assertEquals(1, summary.outcomes().size());
            assertEquals(1, summary.outcomes().get(0).written(), "flagged 应被写入");
            assertEquals(7, field(targetClass, instance, "flagged"), "flagged 应为 7");
        }
    }

    @Test
    void linkageErrorCircuitBreaksAndRecordsLedger() throws Exception {
        String[] pk = uniqueHost("LinkageTarget");
        String pkg = pk[0];
        String host = pk[1];
        String sn = simpleName(host);
        String v1 = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private int a = 1;\n"
                + "    private int b = 2;\n"
                + "    private int sum;\n"
                + "    public " + sn + "() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class " + sn + " {\n"
                + "    private int a = 1;\n"
                + "    private int b = 2;\n"
                + "    private int sum;\n"
                + "    public " + sn + "() { this.sum = this.a + this.b; }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("boundary-linkage"))) {
            Class<?> targetClass = defineTracked(compiler, host, v1);
            Object instance = targetClass.getDeclaredConstructor().newInstance();
            assertTrue(TrackedInstances.hasTracked(targetClass));
            InitFixPlan plan = analyze(compiler, host, v2, targetClass, Set.of("a:I", "b:I"));
            assertTrue(InitFixEngine.hasInstanceFieldWork(plan), "sum 字段应有实例字段补丁工作");
            injectBadPatchHandle(targetClass, plan, "sum");
            InitFixRuntimeDriver.ApplySummary summary = InitFixEngine.apply(plan, targetClass);
            assertEquals(1, summary.outcomes().size());
            assertTrue(summary.outcomes().get(0).failed() > 0, "LinkageError 应被计为 failed");
            assertTrue(InitFixEngine.ledger().snapshot(targetClass).stream()
                    .anyMatch(s -> s.contains("sum") && s.contains("RUNTIME_EXCEPTION")),
                    "台账应记录 sum=RUNTIME_EXCEPTION: " + InitFixEngine.ledger().snapshot(targetClass));
        }
    }

    private static void injectBadPatchHandle(Class<?> targetClass, InitFixPlan plan, String fieldName) throws Exception {
        String internalName = targetClass.getName().replace('.', '/');
        String methodName = "init$" + fieldName;
        String methodDesc = "(L" + internalName + ";)Ljava/lang/Object;";
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        String patchName = internalName + "$$BadPatch";
        writer.visit(Opcodes.V17, Opcodes.ACC_SYNTHETIC | Opcodes.ACC_FINAL,
                patchName, null, "java/lang/Object", null);
        MethodVisitor mv = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                methodName, methodDesc, null, null);
        mv.visitCode();
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/NoClassDefFoundError");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn("simulated linkage error");
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/NoClassDefFoundError",
                "<init>", "(Ljava/lang/String;)V", false);
        mv.visitInsn(Opcodes.ATHROW);
        mv.visitMaxs(3, 1);
        mv.visitEnd();
        writer.visitEnd();
        byte[] bytes = writer.toByteArray();
        Class<?> badClass = MethodHandles.lookup().defineClass(bytes);
        Method badMethod = badClass.getDeclaredMethod(methodName, targetClass);
        badMethod.setAccessible(true);
        java.lang.reflect.Field cacheField = InitFixPatchEmitter.class.getDeclaredField("PATCH_CACHE");
        cacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<Class<?>, Map<String, InitFixPatchEmitter.PatchHandle>> cache =
                (Map<Class<?>, Map<String, InitFixPatchEmitter.PatchHandle>>) cacheField.get(null);
        String cacheKey = fieldName + "/" + plan.results().get(fieldName).slice().fingerprint();
        cache.computeIfAbsent(targetClass, k -> new java.util.HashMap<>())
                .put(cacheKey, new InitFixPatchEmitter.PatchHandle(badClass, badMethod,
                        plan.results().get(fieldName).slice()));
    }

    private static Class<?> defineTracked(TestClassCompiler compiler, String host, String v1Source) throws Exception {
        compiler.compileV1(host, v1Source);
        compiler.publishV1(host);
        byte[] raw = Files.readAllBytes(compiler.watchRoot().resolve(host.replace('.', '/') + ".class"));
        byte[] instrumented = InstanceFieldInitSupport.instrumentConstructors(raw);
        return MethodHandles.lookup().defineClass(instrumented);
    }

    private static InitFixPlan analyze(TestClassCompiler compiler, String host, String v2Source,
                                        Class<?> targetClass, Set<String> oldFieldKeys) throws Exception {
        compiler.publishV2(host, v2Source);
        byte[] v2Bytes = Files.readAllBytes(compiler.watchRoot().resolve(host.replace('.', '/') + ".class"));
        return InitFixEngine.analyze(host, targetClass, oldFieldKeys, v2Bytes, targetClass.getClassLoader());
    }

    private static Object field(Class<?> type, Object instance, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    private static String simpleName(String host) { return host.substring(host.lastIndexOf('.') + 1); }

    private static String[] uniqueHost(String simpleName) {
        String suffix = Long.toHexString(System.nanoTime());
        return new String[]{"lab.watt.hotreload.core.redefine.initfix",
                "lab.watt.hotreload.core.redefine.initfix." + simpleName + suffix};
    }
}