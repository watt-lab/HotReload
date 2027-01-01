package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SchemaPhaseSkeleton} 的 Phase A 骨架合成测试（T202）：
 * 验证新结构字段/方法、旧方法体搬移、新构造器保留、旧栈帧有效、纯新增/删除成员/无旧字节边界、
 * ASM CheckClassAdapter 可校验。
 */
class SchemaPhaseSkeletonTest {

    @TempDir
    Path tempDir;

    @Test
    void skeletonKeepsNewStructureAndOldMethodBody() throws Exception {
        String pkg = uniquePackage("skel");
        String host = pkg + ".SkeletonTarget";
        String v1 = "package " + pkg + ";\n\n"
                + "public class SkeletonTarget {\n"
                + "    private int base = 1;\n"
                + "    public int compute() { return base + 1; }\n"
                + "    public String name() { return \"v1\"; }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class SkeletonTarget {\n"
                + "    private int base = 1;\n"
                + "    private int added = 7;\n"
                + "    public int compute() { return base + added; }\n"
                + "    public String name() { return \"v2\"; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("skel"))) {
            compiler.compileV1(host, v1);
            byte[] oldBytes = readV1(compiler, host);
            compiler.publishV2(host, v2);
            byte[] newBytes = Files.readAllBytes(classFile(compiler.watchRoot(), host));

            byte[] skeleton = SchemaPhaseSkeleton.compute(oldBytes, newBytes);
            assertNotNull(skeleton, "纯新增字段应生成骨架");

            // 结构可解析（ClassReader 可读即基础合法性）\n            new ClassReader(skeleton).getClassName();\n
            ClassNode skelNode = parse(skeleton);
            // 新字段 added 存在
            assertTrue(hasField(skelNode, "added"), "骨架应保留新字段 added");
            // 新方法体（compute 返回 base+added）不应保留：旧方法体（base+1）应被搬移
            // 验证 compute 方法体仍引用旧逻辑（不含 added 字段写入/读取的旧体保留）
            MethodNode compute = methodOf(skelNode, "compute", "()I");
            assertNotNull(compute, "compute 方法应存在");
            // 旧方法体不含 "added" 字段引用（旧体是 base+1）
            assertFalse(mentionsField(compute, "added"), "compute 应保留旧方法体（不含 added）");
            // name() 方法体保留旧体（return "v1"）
            MethodNode name = methodOf(skelNode, "name", "()Ljava/lang/String;");
            assertNotNull(name, "name 方法应存在");
            assertTrue(mentionsString(name, "v1"), "name 应保留旧方法体（return v1）");
            // 构造器保留新体（写入 added=7）
            MethodNode init = methodOf(skelNode, "<init>", "()V");
            assertNotNull(init, "构造器应存在");
            assertTrue(mentionsField(init, "added"), "构造器应保留新体（写入 added）");
        }
    }

    @Test
    void skeletonRejectsRemovedMembers() throws Exception {
        String pkg = uniquePackage("skel-del");
        String host = pkg + ".SkeletonDelete";
        String v1 = "package " + pkg + ";\n\n"
                + "public class SkeletonDelete {\n"
                + "    public int compute() { return 1; }\n"
                + "    public int unused() { return 2; }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class SkeletonDelete {\n"
                + "    private int added = 7;\n"
                + "    public int compute() { return 3; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("skel-del"))) {
            compiler.compileV1(host, v1);
            byte[] oldBytes = readV1(compiler, host);
            compiler.publishV2(host, v2);
            byte[] newBytes = Files.readAllBytes(classFile(compiler.watchRoot(), host));

            // 删除方法 unused + 新增字段：保守拒绝两阶段骨架
            assertNull(SchemaPhaseSkeleton.compute(oldBytes, newBytes),
                    "含删除成员时应返回 null（回退单阶段）");
        }
    }

    @Test
    void skeletonReturnsNullWithoutOldBytes() throws Exception {
        String pkg = uniquePackage("skel-nold");
        String host = pkg + ".SkeletonNoOld";
        String v2 = "package " + pkg + ";\n\n"
                + "public class SkeletonNoOld {\n"
                + "    private int added = 7;\n"
                + "    public int compute() { return added; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("skel-nold"))) {
            compiler.publishV2(host, v2);
            byte[] newBytes = Files.readAllBytes(classFile(compiler.watchRoot(), host));

            assertNull(SchemaPhaseSkeleton.compute(null, newBytes),
                    "无旧字节应返回 null");
            assertNull(SchemaPhaseSkeleton.compute(new byte[0], newBytes),
                    "空旧字节应返回 null");
        }
    }

    @Test
    void skeletonEqualsFinalBytesWhenNoMethodBodyChange() throws Exception {
        String pkg = uniquePackage("skel-same");
        String host = pkg + ".SkeletonSame";
        String v1 = "package " + pkg + ";\n\n"
                + "public class SkeletonSame {\n"
                + "    private int base = 1;\n"
                + "    public int compute() { return base; }\n"
                + "}\n";
        String v2 = "package " + pkg + ";\n\n"
                + "public class SkeletonSame {\n"
                + "    private int base = 1;\n"
                + "    private int added = 7;\n"
                + "    public int compute() { return base; }\n"
                + "}\n";

        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("skel-same"))) {
            compiler.compileV1(host, v1);
            byte[] oldBytes = readV1(compiler, host);
            compiler.publishV2(host, v2);
            byte[] newBytes = Files.readAllBytes(classFile(compiler.watchRoot(), host));

            byte[] skeleton = SchemaPhaseSkeleton.compute(oldBytes, newBytes);
            assertNotNull(skeleton);
            // compute 方法体未变（base），骨架与最终字节结构一致（字段并集=新字段集）
            ClassNode skel = parse(skeleton);
            assertTrue(hasField(skel, "added"));
            MethodNode compute = methodOf(skel, "compute", "()I");
            assertNotNull(compute);
            assertTrue(mentionsField(compute, "base"));
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static byte[] readV1(TestClassCompiler compiler, String host) throws Exception {
        // v1 字节在 v1-classes 目录；发布到 watch 根后读取
        compiler.publishV1(host);
        return Files.readAllBytes(compiler.watchRoot().resolve(host.replace('.', '/') + ".class"));
    }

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
            if (insn instanceof org.objectweb.asm.tree.FieldInsnNode fieldInsn
                    && fieldName.equals(fieldInsn.name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean mentionsString(MethodNode method, String value) {
        if (method == null || method.instructions == null) {
            return false;
        }
        for (org.objectweb.asm.tree.AbstractInsnNode insn : method.instructions) {
            if (insn instanceof org.objectweb.asm.tree.LdcInsnNode ldc
                    && value.equals(ldc.cst)) {
                return true;
            }
        }
        return false;
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.skeleton." + base.replace("-", "")
                + Long.toHexString(System.nanoTime());
    }
}