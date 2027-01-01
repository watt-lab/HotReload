package lab.watt.hotreload.core.redefine.initfix;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link InitFixEffectGate} 测试：白名单/黑名单/未知默认拒绝、StringBuilder 接收者敏感、
 * GETSTATIC 窄白名单、GETFIELD 可访问性。变异说明：去掉白名单表（例如把
 * {@code ALLOWED_STATIC_CALLS} 清空）会让 {@link #whitelistedPureCallsPass()} 变红。
 */
class InitFixEffectGateTest {

    private static final String HOST = "lab/watt/hotreload/generated/GateHost";

    @Test
    void whitelistedPureCallsPass() {
        InsnList list = new InsnList();
        list.add(new LdcInsnNode("a b"));
        list.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String",
                "trim", "()Ljava/lang/String;", false));
        assertNull(InitFixEffectGate.checkSlice(list, HOST, java.util.Set.of(), null, null));
    }

    @Test
    void blacklistedEnvironmentCallsRejected() {
        InsnList list = new InsnList();
        list.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/System",
                "currentTimeMillis", "()J", false));
        assertNotNull(InitFixEffectGate.checkSlice(list, HOST, java.util.Set.of(), null, null));
    }

    @Test
    void blacklistedRandomRejected() {
        InsnList list = new InsnList();
        list.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/Random",
                "nextInt", "()I", false));
        assertNotNull(InitFixEffectGate.checkSlice(list, HOST, java.util.Set.of(), null, null));
    }

    @Test
    void unknownStaticCallRejected() {
        InsnList list = new InsnList();
        list.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer",
                "sum", "(II)I", false));
        assertNotNull(InitFixEffectGate.checkSlice(list, HOST, java.util.Set.of(), null, null));
    }

    @Test
    void defaultLocaleToLowerCaseRejected() {
        // String.toLowerCase() 无参（依赖默认 Locale）拒绝
        InsnList list = new InsnList();
        list.add(new LdcInsnNode("ABC"));
        list.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String",
                "toLowerCase", "()Ljava/lang/String;", false));
        assertNotNull(InitFixEffectGate.checkSlice(list, HOST, java.util.Set.of(), null, null));
    }

    @Test
    void localeAwareToLowerCasePasses() {
        InsnList list = new InsnList();
        list.add(new LdcInsnNode("ABC"));
        list.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/String",
                "toLowerCase", "(Ljava/util/Locale;)Ljava/lang/String;", false));
        assertNull(InitFixEffectGate.checkSlice(list, HOST, java.util.Set.of(), null, null));
    }

    @Test
    void stringBuilderAppendAllowedAtGateLevel() {
        // gate 层放行 StringBuilder.append（接收者是否来自切片内 NEW 由提取器符号模拟保证）
        InsnList list = new InsnList();
        list.add(new LdcInsnNode("x"));
        list.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder",
                "append", "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false));
        assertNull(InitFixEffectGate.checkSlice(list, HOST, java.util.Set.of(), null, null));
    }

    @Test
    void getStaticNonConstantRejected() {
        // 读取无法解析为 static final 常量的静态字段 → 拒绝
        InsnList list = new InsnList();
        list.add(new FieldInsnNode(Opcodes.GETSTATIC, "lab/watt/hotreload/generated/Missing",
                "value", "I"));
        assertNotNull(InitFixEffectGate.checkSlice(list, HOST, java.util.Set.of(), null, null));
    }

    @Test
    void getFieldExternalClassRejected() {
        InsnList list = new InsnList();
        list.add(new FieldInsnNode(Opcodes.GETFIELD, "java/lang/Object",
                "hashCode", "I"));
        assertNotNull(InitFixEffectGate.checkSlice(list, HOST, java.util.Set.of(), null, null));
    }

    @Test
    void arrayOpcodeRejected() {
        InsnList list = new InsnList();
        list.add(new InsnNode(Opcodes.ANEWARRAY));
        assertNotNull(InitFixEffectGate.checkSlice(list, HOST, java.util.Set.of(), null, null));
    }

    @Test
    void monitorRejected() {
        InsnList list = new InsnList();
        list.add(new InsnNode(Opcodes.MONITORENTER));
        assertNotNull(InitFixEffectGate.checkSlice(list, HOST, java.util.Set.of(), null, null));
    }
}
