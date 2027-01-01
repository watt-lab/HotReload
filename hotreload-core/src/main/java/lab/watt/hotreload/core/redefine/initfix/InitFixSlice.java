package lab.watt.hotreload.core.redefine.initfix;

import org.objectweb.asm.tree.AbstractInsnNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 单个新增实例字段的初值切片（InitFix v2 数据模型）。
 *
 * <p>切片是根构造器中目标字段 {@code PUTFIELD} 之前的一段可证明安全的直线指令序列
 * （不含 {@code PUTFIELD} 本身），重放时在隐藏伴生类方法中重新执行以计算初值。</p>
 *
 * @param instructions     标准化指令序列（已做参数回溯改写，按执行顺序）
 * @param needsThisParam  方法签名是否需要 {@code Host} receiver 参数（切片读取 {@code this} 字段时为真）
 * @param perInstance     是否需要逐实例求值（切片依赖实例字段/参数回溯时为真；纯常量可每类求值一次）
 * @param fingerprint     替换参数后的指令指纹（opcode + 操作数稳定哈希），用于多根构造器共识
 * @param dependencies    切片读取的其他实例字段名（运行时依赖，需拓扑序先写）
 * @param paramBacktrack  构造器参数槽位 → 不可变字段名映射（{@code ALOAD n} 改写为 {@code GETFIELD this.<f>}）
 * @param constantValue   切片可静态求值为常量时的值（否则 {@code null}，用于 T0 判定）
 */
record InitFixSlice(List<AbstractInsnNode> instructions, boolean needsThisParam, boolean perInstance,
                    String fingerprint, Set<String> dependencies,
                    Map<Integer, String> paramBacktrack, Object constantValue) {

    InitFixSlice {
        instructions = List.copyOf(instructions);
        dependencies = Set.copyOf(dependencies);
        paramBacktrack = Map.copyOf(paramBacktrack);
    }

    boolean isEmpty() {
        return instructions.isEmpty();
    }
}
