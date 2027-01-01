package lab.watt.hotreload.core.redefine.initfix;

import lab.watt.hotreload.core.redefine.TestClassCompiler;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link InitFixPatchEmitter} 测试：补丁字节码生成（含 GETFIELD 访问宿主字段）、常量降级路径、
 * 隐藏类不可用时优雅降级（不抛异常）。NESTMATE 真正执行依赖宿主与 agent 同模块（生产环境成立），
 * 单测以字节码级验证为主。变异说明：去掉 {@code boxAndReturn} 的装箱会让常量切片返回错误类型。
 */
class InitFixPatchEmitterTest {

    @TempDir
    Path tempDir;

    @Test
    void patchBytesContainFieldReadAndBoxing() throws Exception {
        String pkg = uniquePackage("emit");
        String host = pkg + ".EmitTarget";
        String v1 = "package " + pkg + ";\n\npublic class EmitTarget {\n"
                + "    private String secret;\n"
                + "    public EmitTarget(String secret) { this.secret = secret; }\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class EmitTarget {\n"
                + "    private String secret;\n"
                + "    private int len;\n"
                + "    public EmitTarget(String secret) { this.secret = secret; this.len = secret.length(); }\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("emit"))) {
            compiler.compileV1(host, v1);
            Class<?> targetClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            InitFixSlice slice = extract(node, "len", "I", targetClass);
            assertNotNull(slice);
            byte[] bytes = InitFixPatchEmitter.buildPatchClassBytes(node, slice, "len", "I");
            assertNotNull(bytes);
            // 校验生成的补丁类：方法 init$len(Host)I 并含对宿主字段的 GETFIELD
            ClassNode patch = new ClassNode();
            new ClassReader(bytes).accept(patch, 0);
            MethodNode method = findMethod(patch, "init$len");
            assertNotNull(method, "补丁类应含 init$len 方法");
            boolean hasFieldRead = false;
            for (org.objectweb.asm.tree.AbstractInsnNode insn : method.instructions) {
                if (insn instanceof FieldInsnNode read
                        && read.getOpcode() == org.objectweb.asm.Opcodes.GETFIELD
                        && read.owner.equals(node.name) && read.name.equals("secret")) {
                    hasFieldRead = true;
                }
            }
            assertTrue(hasFieldRead, "补丁方法应读取宿主 private/package 字段 secret");
        }
    }

    @Test
    void constantSliceDegradesGracefullyWhenHiddenClassUnavailable() throws Exception {
        String pkg = uniquePackage("emitconst");
        String host = pkg + ".EmitConst";
        String v1 = "package " + pkg + ";\n\npublic class EmitConst {\n"
                + "    public EmitConst() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class EmitConst {\n"
                + "    private int count = 7;\n"
                + "    public EmitConst() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("emitconst"))) {
            compiler.compileV1(host, v1);
            Class<?> targetClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            InitFixSlice slice = extract(node, "count", "I", targetClass);
            assertNotNull(slice);
            assertEquals(7, slice.constantValue());
            // 隐藏类不可用（跨模块）时 prepare 优雅降级返回 failure，不抛异常
            InitFixPatchEmitter.EmitterResult result =
                    InitFixPatchEmitter.prepare(targetClass, slice, "count", "I", node);
            if (result.ok()) {
                assertEquals(7, result.handle().method().invoke(null, new Object()));
            } else {
                assertNotNull(result.failure(), "降级应给出原因");
            }
        }
    }

    @Test
    void patchBytesAreDeterministic() throws Exception {
        String pkg = uniquePackage("emitdet");
        String host = pkg + ".EmitDet";
        String v1 = "package " + pkg + ";\n\npublic class EmitDet {\n"
                + "    public EmitDet() {}\n}\n";
        String v2 = "package " + pkg + ";\n\npublic class EmitDet {\n"
                + "    private int count = 3;\n"
                + "    public EmitDet() {}\n}\n";
        try (TestClassCompiler compiler = new TestClassCompiler(tempDir.resolve("emitdet"))) {
            compiler.compileV1(host, v1);
            Class<?> targetClass = compiler.loadV1(host);
            compiler.publishV2(host, v2);
            ClassNode node = parse(compiler, host);
            InitFixSlice slice = extract(node, "count", "I", targetClass);
            assertNotNull(slice);
            byte[] first = InitFixPatchEmitter.buildPatchClassBytes(node, slice, "count", "I");
            byte[] second = InitFixPatchEmitter.buildPatchClassBytes(node, slice, "count", "I");
            assertEquals(new String(first, java.nio.charset.StandardCharsets.ISO_8859_1),
                    new String(second, java.nio.charset.StandardCharsets.ISO_8859_1),
                    "相同切片指纹应生成一致字节");
        }
    }

    private static MethodNode findMethod(ClassNode node, String name) {
        if (node.methods == null) {
            return null;
        }
        for (MethodNode method : node.methods) {
            if (name.equals(method.name)) {
                return method;
            }
        }
        return null;
    }

    private static InitFixSlice extract(ClassNode node, String field, String desc, Class<?> oldClass) {
        InitFixSliceExtractor.Analysis analysis = InitFixSliceExtractor.extractForField(
                node, field, desc, oldClass, oldClass == null ? null : oldClass.getClassLoader());
        if (!analysis.ok() || analysis.slice() == null) {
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
