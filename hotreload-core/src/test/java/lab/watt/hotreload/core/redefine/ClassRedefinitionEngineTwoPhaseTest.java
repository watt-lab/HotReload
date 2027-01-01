package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ClassRedefinitionEngine} 两阶段 Schema-First 集成测试（T204）：
 * 验证 A→B→C 顺序、Phase A 成功不记摘要、Phase C 成功记摘要、C 失败进 failed 且不触发后续、
 * 批量回退、纯方法体仍单阶段、InitFix 分析拒绝不影响安全门/其他类。
 */
class ClassRedefinitionEngineTwoPhaseTest {

    @TempDir
    Path tempDir;

    @Test
    void twoPhaseSubmitsSkeletonThenFinalAndRecordsDigest() throws Exception {
        String pkg = uniquePackage("two-phase");
        String host = pkg + ".TwoPhaseTarget";
        String v1 = "package " + pkg + ";\n\n"
                + "public class TwoPhaseTarget {\n"
                + "    private int base = 1;\n"
                + "    public int compute() { return base + 1; }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class TwoPhaseTarget {\n"
                + "    private int base = 1;\n"
                + "    private int added = 7;\n"
                + "    public int compute() { return base + added; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("two-phase"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Object instance = hostClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(host, v2);
                byte[] v2Bytes = Files.readAllBytes(classFile(compiler.watchRoot(), host));

                FakeInstrumentation fake = new FakeInstrumentation(hostClass);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

                RedefinitionResult result = engine.redefine(List.of(host));
                assertEquals(List.of(hostClass), result.redefined(), "两阶段最终应成功: " + result);
                // Phase A 骨架 + Phase C 最终：2 次 redefine
                assertEquals(2, fake.definitions().size(), "应先提交骨架再提交最终字节");
                byte[] skeleton = fake.definitions().get(0).getDefinitionClassFile();
                byte[] finalBytes = fake.definitions().get(1).getDefinitionClassFile();
                assertFalse(java.util.Arrays.equals(skeleton, finalBytes), "骨架与最终字节应不同");
                // 骨架保留旧 compute 方法体（不含 added），最终字节含新体（含 added）
                assertTrue(mentionsField(methodOf(parse(skeleton), "compute", "()I"), "base"),
                        "骨架 compute 应保留旧方法体");
                assertFalse(mentionsField(methodOf(parse(skeleton), "compute", "()I"), "added"),
                        "骨架 compute 不应引用新字段 added");
                assertTrue(mentionsField(methodOf(parse(finalBytes), "compute", "()I"), "added"),
                        "最终 compute 应引用新字段 added");
                // 骨架含新字段 added（新结构）
                assertTrue(hasField(parse(skeleton), "added"), "骨架应保留新结构字段 added");

                // Phase C 成功后才记摘要：再次 redefine 应跳过
                RedefinitionResult again = engine.redefine(List.of(host));
                assertTrue(again.redefined().isEmpty(), "Phase C 成功后摘要应匹配原始字节，跳过未变类");
                assertEquals(2, fake.definitions().size(), "跳过不应新增 redefine");
            } finally {
                TrackedInstances.clear(hostClass);
            }
        }
    }

    @Test
    void phaseCFailureKeepsSkeletonAndDoesNotRecordDigest() throws Exception {
        String pkg = uniquePackage("two-phase-cfail");
        String host = pkg + ".TwoPhaseCFail";
        String v1 = "package " + pkg + ";\n\n"
                + "public class TwoPhaseCFail {\n"
                + "    private int base = 1;\n"
                + "    public int compute() { return base + 1; }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class TwoPhaseCFail {\n"
                + "    private int base = 1;\n"
                + "    private int added = 7;\n"
                + "    public int compute() { return base + added; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("two-phase-cfail"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Object instance = hostClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(host, v2);

                FakeInstrumentation fake = new FakeInstrumentation(hostClass);
                // 第 2 次 redefine（Phase C）失败
                fake.failOnCall(2);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

                RedefinitionResult result = engine.redefine(List.of(host));
                assertTrue(result.redefined().isEmpty(), "Phase C 失败时不得记为已重定义");
                assertFalse(result.failed().isEmpty(), "Phase C 失败应记录失败");
                // Phase A 骨架已提交（1 次），Phase C 失败
                assertEquals(1, fake.definitions().size(), "仅 Phase A 骨架提交成功");
                byte[] skeleton = fake.definitions().get(0).getDefinitionClassFile();
                assertTrue(hasField(parse(skeleton), "added"), "停留在骨架状态");

                // Phase A 成功但 C 失败：摘要未记录，再次 redefine 应重新提交
                FakeInstrumentation fake2 = new FakeInstrumentation(hostClass);
                ClassRedefinitionEngine engine2 =
                        new ClassRedefinitionEngine(fake2.proxy(), List.of(compiler.watchRoot()));
                RedefinitionResult retry = engine2.redefine(List.of(host));
                assertFalse(retry.redefined().isEmpty(), "Phase C 失败后摘要未记录，应重新提交重试");
            } finally {
                TrackedInstances.clear(hostClass);
            }
        }
    }

    @Test
    void pureMethodBodyChangeStaysSinglePhase() throws Exception {
        String pkg = uniquePackage("two-phase-single");
        String host = pkg + ".SinglePhaseTarget";
        String v1 = "package " + pkg + ";\n\n"
                + "public class SinglePhaseTarget {\n"
                + "    private int base = 1;\n"
                + "    public int compute() { return base + 1; }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class SinglePhaseTarget {\n"
                + "    private int base = 1;\n"
                + "    public int compute() { return base + 2; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("two-phase-single"))) {
            compiler.compileV1(host, v1);
            Class<?> hostClass = compiler.loadV1(host);
            Object instance = hostClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(instance);
            try {
                compiler.publishV2(host, v2);

                FakeInstrumentation fake = new FakeInstrumentation(hostClass);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

                RedefinitionResult result = engine.redefine(List.of(host));
                assertEquals(List.of(hostClass), result.redefined());
                // 纯方法体变更（无新增实例字段补丁）：单阶段，1 次 redefine
                assertEquals(1, fake.definitions().size(), "纯方法体变更应保持单阶段");
            } finally {
                TrackedInstances.clear(hostClass);
            }
        }
    }

    @Test
    void initfixAnalysisRejectionSkipsClassButNotSibling() throws Exception {
        String pkg = uniquePackage("two-phase-reject");
        String rejected = pkg + ".RejectedTarget";
        String rejectedV1 = "package " + pkg + ";\n\n"
                + "public class RejectedTarget {\n"
                + "    public int compute() { return 1; }\n"
                + "}\n";
        String rejectedV2 = "package " + pkg + ";\n\n"
                + "public class RejectedTarget {\n"
                + "    private long stamp = System.currentTimeMillis();\n"
                + "    public int compute() { return 2; }\n"
                + "}\n";
        String sibling = pkg + ".SiblingTarget";
        String siblingV1 = "package " + pkg + ";\n\n"
                + "public class SiblingTarget {\n"
                + "    public int compute() { return 1; }\n"
                + "}\n";
        String siblingV2 = "package " + pkg + ";\n\n"
                + "public class SiblingTarget {\n"
                + "    public int compute() { return 2; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("two-phase-reject"))) {
            compiler.compileV1(rejected, rejectedV1);
            compiler.compileV1(sibling, siblingV1);
            Class<?> rejectedClass = compiler.loadV1(rejected);
            Class<?> siblingClass = compiler.loadV1(sibling);
            Object rejectedInstance = rejectedClass.getDeclaredConstructor().newInstance();
            TrackedInstances.register(rejectedInstance);
            try {
                compiler.publishV2(rejected, rejectedV2);
                compiler.publishV2(sibling, siblingV2);

                FakeInstrumentation fake = new FakeInstrumentation(rejectedClass, siblingClass);
                ClassRedefinitionEngine engine =
                        new ClassRedefinitionEngine(fake.proxy(), List.of(compiler.watchRoot()));

                RedefinitionResult result = engine.redefine(List.of(rejected, sibling));
                // RejectedTarget：非零初值字段切片提取失败 → 整类 fail-closed 跳过
                assertTrue(result.skipped().contains(rejected),
                        "分析拒绝的类应跳过: " + result);
                // SiblingTarget：纯方法体变更 → 正常单阶段重定义
                assertTrue(result.redefined().contains(siblingClass),
                        "安全门/分析拒绝不影响其他类: " + result);
                assertFalse(result.failed().contains(siblingClass.getName()),
                        "兄弟类不应失败: " + result);
            } finally {
                TrackedInstances.clear(rejectedClass);
            }
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static Path classFile(Path root, String className) {
        return root.resolve(className.replace('.', '/') + ".class");
    }

    private static ClassNode parse(byte[] bytes) {
        ClassReader reader = new ClassReader(bytes);
        ClassNode node = new ClassNode();
        reader.accept(node, ClassReader.SKIP_DEBUG);
        return node;
    }

    private static boolean hasField(ClassNode node, String name) {
        if (node.fields == null) {
            return false;
        }
        for (org.objectweb.asm.tree.FieldNode field : node.fields) {
            if (name.equals(field.name)) {
                return true;
            }
        }
        return false;
    }

    private static MethodNode methodOf(ClassNode node, String name, String desc) {
        if (node.methods == null) {
            return null;
        }
        for (MethodNode method : node.methods) {
            if (name.equals(method.name) && desc.equals(method.desc)) {
                return method;
            }
        }
        return null;
    }

    private static boolean mentionsField(MethodNode method, String fieldName) {
        if (method == null || method.instructions == null) {
            return false;
        }
        for (org.objectweb.asm.tree.AbstractInsnNode insn : method.instructions) {
            if (insn instanceof FieldInsnNode fieldInsn && fieldName.equals(fieldInsn.name)) {
                return true;
            }
        }
        return false;
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.twophase." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }
}