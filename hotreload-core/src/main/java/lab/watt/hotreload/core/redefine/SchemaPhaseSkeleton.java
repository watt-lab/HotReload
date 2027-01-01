package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;
import lab.watt.hotreload.core.redefine.safety.ClassStructureDiff;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.HashMap;
import java.util.Map;

/**
 * 两阶段 Schema-First 的 Phase A 骨架合成（FR-TWO-02，plan 5.1）。
 *
 * <p>以新字节为骨架（保留新 fields/methods/inner classes/nest/record/enum/注解/版本），
 * 对在新旧都存在的非 {@code <init>}/{@code <clinit>} 方法，用旧类字节中对应旧方法的
 * {@link MethodNode} 指令/labels/try-catch 直接替换新方法体（保留旧 frames，{@code ClassWriter(COMPUTE_MAXS)}
 * 不重算帧）；{@code <init>}/{@code <clinit>} 保留新体；新方法保留新体。</p>
 *
 * <p>保守策略：本类若存在删除/签名变化成员（{@link ClassStructureDiff#hasDeletedOrChangedMembers()}），
 * 或旧字节不可读，返回 {@code null}（调用方回退单阶段，避免复用旧方法体引用已删成员导致悬空引用）。</p>
 */
public final class SchemaPhaseSkeleton {

    private SchemaPhaseSkeleton() {
    }

    /**
     * 合成 Phase A 骨架字节。
     *
     * @param oldBytes 旧类字节（可读时提供；不可读返回 {@code null} 跳过两阶段）
     * @param newBytes 最终新字节（未插桩原始字节）
     * @return Phase A 字节；无需/无法两阶段时返回 {@code null}
     */
    public static byte[] compute(byte[] oldBytes, byte[] newBytes) {
        if (newBytes == null || newBytes.length == 0) {
            return null;
        }
        ClassNode newNode = parseWithFrames(newBytes);
        if (newNode == null) {
            return null;
        }
        if (oldBytes == null || oldBytes.length == 0) {
            // 无旧字节：无法复用旧方法体，跳过两阶段
            return null;
        }
        ClassNode oldNode = parseWithFrames(oldBytes);
        if (oldNode == null) {
            return null;
        }
        // 保守：存在删除/签名变化成员时不复用旧方法体（避免悬空引用），回退单阶段
        ClassStructureDiff.ClassInfo oldInfo = ClassStructureDiff.fromBytes(oldBytes);
        ClassStructureDiff.ClassInfo newInfo = ClassStructureDiff.fromBytes(newBytes);
        if (oldInfo != null && newInfo != null) {
            ClassStructureDiff.DiffResult diff = ClassStructureDiff.diff(oldInfo, newInfo);
            if (diff.hasDeletedOrChangedMembers()) {
                HotReloadLog.debug("[schema-phase] class " + newNode.name
                        + " has removed/changed members; skip two-phase skeleton (fallback to single-phase)");
                return null;
            }
        }
        // 旧方法索引：name+desc -> MethodNode
        Map<String, MethodNode> oldMethods = new HashMap<>();
        if (oldNode.methods != null) {
            for (MethodNode method : oldNode.methods) {
                oldMethods.put(method.name + method.desc, method);
            }
        }
        // 替换非构造器方法体：直接复用旧 MethodNode 的指令/异常表（frames 随之保留）
        if (newNode.methods != null) {
            for (MethodNode newMethod : newNode.methods) {
                if (newMethod.name != null && (newMethod.name.equals("<init>")
                        || newMethod.name.equals("<clinit>"))) {
                    continue; // 构造器/静态初始化器保留新体
                }
                MethodNode oldMethod = oldMethods.get(newMethod.name + newMethod.desc);
                if (oldMethod != null && oldMethod.instructions != null
                        && oldMethod.instructions.size() > 0) {
                    // 复用旧方法体节点（指令/labels/try-catch/frames 整体移交，不重算帧）
                    newMethod.instructions = oldMethod.instructions;
                    newMethod.tryCatchBlocks = oldMethod.tryCatchBlocks;
                    newMethod.visibleLocalVariableAnnotations = oldMethod.visibleLocalVariableAnnotations;
                    newMethod.invisibleLocalVariableAnnotations = oldMethod.invisibleLocalVariableAnnotations;
                }
                // 旧方法不存在则保留新体（新方法/签名一致但旧缺失时由安全门已处理）
            }
        }
        // COMPUTE_MAXS：只重算 maxStack/maxLocals，不重算 frames（旧 frames 原样写入）
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        newNode.accept(writer);
        return writer.toByteArray();
    }

    /** 解析为 ClassNode（保留 frames，用于复用旧方法体）。 */
    private static ClassNode parseWithFrames(byte[] bytes) {
        try {
            ClassReader reader = new ClassReader(bytes);
            ClassNode node = new ClassNode();
            reader.accept(node, 0);
            return node;
        } catch (Throwable t) {
            HotReloadLog.debug("[schema-phase] cannot parse class bytes: " + t);
            return null;
        }
    }
}