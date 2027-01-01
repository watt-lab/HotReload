package lab.watt.hotreload.core.redefine.initfix;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 切片提取器（FR-INIT-03/05）：对根构造器做符号数据流（等价于 ASM Analyzer/SourceInterpreter
 * 的精简实现），反向闭包求值来源，产出标准化 {@link InitFixSlice}。
 *
 * <p>规则：</p>
 * <ul>
 *   <li>只取根构造器（{@code this(...)} 委托构造器不作为 root）；所有根必须覆盖目标字段且
 *       替换参数后的指令指纹一致（多根共识）。</li>
 *   <li>拒绝条件：跨分支/跳转/异常处理边界、跨对象写字段、未知 opcode、非白名单虚调用、
 *       数组写入、外部可变堆写。</li>
 *   <li>参数回溯：切片中的构造器参数必须能改写为 {@code GETFIELD this.&lt;immutable&gt;}；
 *       不可变证明 = final，或 private 且整个 Nest 仅一处 PUTFIELD（只读字节，缺失 fail-closed）。</li>
 * </ul>
 */
final class InitFixSliceExtractor {

    /** 字段切片分析结果：ok=true 且 slice=null 表示"从未写入"（T0）；ok=false 表示拒绝。 */
    record Analysis(boolean ok, String reason, InitFixSlice slice) {

        static Analysis rejected(String reason) {
            return new Analysis(false, reason, null);
        }

        static Analysis neverWritten() {
            return new Analysis(true, "field never written in root constructors", null);
        }

        static Analysis patched(InitFixSlice slice) {
            return new Analysis(true, null, slice);
        }
    }

    /** 参数回溯映射：参数槽位 → 不可变字段（名 + 描述符）。 */
    record ParamSource(String field, String descriptor) {
    }

    private InitFixSliceExtractor() {
    }

    /**
     * 对单个候选字段做全根切片提取 + 共识 + 效应门 + 参数回溯。
     */
    static Analysis extractForField(ClassNode classNode, String fieldName, String fieldDescriptor,
                                     Class<?> oldClass, ClassLoader loader) {
        List<MethodNode> roots = rootConstructors(classNode);
        if (roots.isEmpty()) {
            return Analysis.neverWritten();
        }
        String internalName = classNode.name;
        Set<String> nestMembers = nestMembersOf(classNode);
        InitFixSlice first = null;
        for (MethodNode root : roots) {
            Analysis rootAnalysis = extractFromRoot(classNode, root, fieldName, fieldDescriptor,
                    internalName, nestMembers, oldClass, loader);
            if (!rootAnalysis.ok()) {
                return rootAnalysis;
            }
            if (rootAnalysis.slice() == null) {
                return Analysis.rejected("root constructor " + root.name + root.desc
                        + " does not write field " + fieldName);
            }
            if (first == null) {
                first = rootAnalysis.slice();
            } else if (!first.fingerprint().equals(rootAnalysis.slice().fingerprint())) {
                return Analysis.rejected("multi-root fingerprint mismatch for field " + fieldName
                        + ": " + first.fingerprint() + " vs " + rootAnalysis.slice().fingerprint());
            }
        }
        if (first == null) {
            return Analysis.rejected("no root constructor writes field " + fieldName);
        }
        String gateReason = InitFixEffectGate.checkSlice(first.instructions(), internalName,
                nestMembers, oldClass, loader);
        if (gateReason != null) {
            return Analysis.rejected("effect gate: " + gateReason);
        }
        return Analysis.patched(first);
    }

    /**
     * 根构造器 = 不含 {@code this(...)} 委托的 {@code <init>}。
     */
    private static List<MethodNode> rootConstructors(ClassNode classNode) {
        List<MethodNode> roots = new ArrayList<>();
        if (classNode == null || classNode.methods == null) {
            return roots;
        }
        for (MethodNode method : classNode.methods) {
            if (!"<init>".equals(method.name) || method.instructions == null) {
                continue;
            }
            boolean delegatesToThis = false;
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode call
                        && call.getOpcode() == Opcodes.INVOKESPECIAL
                        && call.name.equals("<init>")
                        && call.owner.equals(classNode.name)) {
                    // this(...) 委托构造器：owner 为自身类名；super(...) 的 owner 为父类，不算委托
                    delegatesToThis = true;
                    break;
                }
            }
            if (!delegatesToThis) {
                roots.add(method);
            }
        }
        return roots;
    }

    private static Set<String> nestMembersOf(ClassNode classNode) {
        if (classNode == null || classNode.nestMembers == null) {
            return Set.of();
        }
        return new LinkedHashSet<>(classNode.nestMembers);
    }

    // ------------------------------------------------------------------
    // 单根构造器切片
    // ------------------------------------------------------------------

    private static Analysis extractFromRoot(ClassNode classNode, MethodNode method,
                                             String fieldName, String fieldDescriptor,
                                             String internalName, Set<String> nestMembers,
                                             Class<?> oldClass, ClassLoader loader) {
        if (method.tryCatchBlocks != null && !method.tryCatchBlocks.isEmpty()) {
            return Analysis.rejected("try-catch block in constructor");
        }
        AbstractInsnNode[] insns = method.instructions.toArray();
        SimResult sim = simulate(method, insns, internalName, fieldName, fieldDescriptor, oldClass);
        if (!sim.ok) {
            return Analysis.rejected(sim.reason);
        }
        if (sim.putfieldIndex < 0) {
            return Analysis.rejected("root constructor " + method.name + method.desc
                    + " does not write field " + fieldName);
        }
        Set<Integer> closure = computeClosure(sim.inputInstrs, sim.value);
        if (closure.isEmpty()) {
            return Analysis.rejected("cannot trace value provenance for field " + fieldName);
        }
        int sliceStart = Integer.MAX_VALUE;
        for (int idx : closure) {
            sliceStart = Math.min(sliceStart, idx);
        }
        if (sliceStart >= sim.putfieldIndex) {
            return Analysis.rejected("empty slice for field " + fieldName);
        }
        // 参数回溯映射：this.<f> = <param> 的赋值（必须在同一根构造器内）
        Map<Integer, ParamSource> backtrack = resolveBacktrack(closure, insns,
                sim.paramFieldAssignments, classNode, internalName, nestMembers, oldClass, loader);
        if (backtrack == null) {
            return Analysis.rejected("parameter backtrack failed: constructor parameter cannot be "
                    + "replayed from an immutable field");
        }
        Set<String> dependencies = new LinkedHashSet<>();
        boolean perInstance = !backtrack.isEmpty();
        List<AbstractInsnNode> sliceInstructions = new ArrayList<>();
        for (int idx = sliceStart; idx < sim.putfieldIndex; idx++) {
            AbstractInsnNode insn = insns[idx];
            if (closure.contains(idx)) {
                List<AbstractInsnNode> rewritten = rewriteInstruction(insn, backtrack, internalName);
                sliceInstructions.addAll(rewritten);
                collectFieldDependencies(rewritten, internalName, dependencies);
                if (insn instanceof FieldInsnNode fieldRead
                        && fieldRead.getOpcode() == Opcodes.GETFIELD
                        && fieldRead.owner.equals(internalName)) {
                    dependencies.add(fieldRead.name);
                    perInstance = true;
                }
            }
        }
        boolean needsThisParam = perInstance;
        String fingerprint = fingerprint(sliceInstructions);
        Object constantValue = sim.value.kind == K_CONST ? sim.value.value : null;
        return Analysis.patched(new InitFixSlice(sliceInstructions, needsThisParam, perInstance,
                fingerprint, dependencies, backtrack.entrySet().stream()
                        .collect(java.util.stream.Collectors.toMap(
                                Map.Entry::getKey, e -> e.getValue().field)),
                constantValue));
    }

    /**
     * 参数回溯：对切片中用到的每个参数槽位，找到不可变字段映射；任一失败返回 null。
     */
    private static Map<Integer, ParamSource> resolveBacktrack(Set<Integer> closure,
                                                               AbstractInsnNode[] insns,
                                                               Map<Integer, String> paramAssignments,
                                                               ClassNode classNode,
                                                               String internalName,
                                                               Set<String> nestMembers,
                                                               Class<?> oldClass,
                                                               ClassLoader loader) {
        Set<Integer> usedParamSlots = new LinkedHashSet<>();
        for (int idx : closure) {
            AbstractInsnNode insn = insns[idx];
            if (insn instanceof VarInsnNode varInsn) {
                int opcode = varInsn.getOpcode();
                // 槽位 0 是 this（非构造器参数），跳过；参数从槽位 1 起
                if (opcode >= Opcodes.ILOAD && opcode <= Opcodes.ALOAD && varInsn.var != 0) {
                    usedParamSlots.add(varInsn.var);
                }
            }
        }
        Map<Integer, ParamSource> backtrack = new HashMap<>();
        for (int slot : usedParamSlots) {
            String field = paramAssignments.get(slot);
            if (field == null) {
                return null;
            }
            String descriptor = fieldDescriptor(classNode, field, oldClass);
            if (descriptor == null || !isImmutableField(classNode, field, descriptor,
                    internalName, nestMembers, oldClass, loader)) {
                return null;
            }
            backtrack.put(slot, new ParamSource(field, descriptor));
        }
        return backtrack;
    }

    /**
     * 不可变证明：final（本类或祖先）；或 private 且整个 Nest 仅一处 PUTFIELD（只读字节，
     * 任一 Nest 成员字节读不到 fail-closed）。跨多层 this$0 覆盖一律拒绝（private 字段
     * 写入计数包含 nest 全部，>1 即拒绝）。
     */
    private static boolean isImmutableField(ClassNode classNode, String fieldName, String descriptor,
                                             String internalName, Set<String> nestMembers,
                                             Class<?> oldClass, ClassLoader loader) {
        int access = fieldAccess(classNode, fieldName, oldClass);
        if (access == -1) {
            return false;
        }
        if ((access & Opcodes.ACC_FINAL) != 0) {
            return true;
        }
        if ((access & Opcodes.ACC_PRIVATE) == 0) {
            return false;
        }
        Set<String> nest = new LinkedHashSet<>(nestMembers);
        nest.add(internalName);
        int writeCount = 0;
        for (String member : nest) {
            byte[] bytes = member.equals(internalName)
                    ? classBytesOf(classNode, descriptor)
                    : readResource(loader, member + ".class");
            if (bytes == null) {
                return false; // fail-closed：读不到 Nest 成员字节
            }
            int memberWrites = countPutField(bytes, member, fieldName);
            if (memberWrites < 0) {
                return false;
            }
            writeCount += memberWrites;
            if (writeCount > 1) {
                return false;
            }
        }
        return writeCount == 1;
    }

    private static int fieldAccess(ClassNode classNode, String fieldName, Class<?> oldClass) {
        if (classNode != null && classNode.fields != null) {
            for (FieldNode field : classNode.fields) {
                if (fieldName.equals(field.name)) {
                    return field.access;
                }
            }
        }
        if (oldClass != null) {
            for (Class<?> type = oldClass; type != null; type = type.getSuperclass()) {
                try {
                    Field field = type.getDeclaredField(fieldName);
                    return field.getModifiers();
                } catch (NoSuchFieldException ignored) {
                    // 继续向祖先查找
                } catch (Throwable ignored) {
                    return -1;
                }
            }
        }
        return -1;
    }

    private static String fieldDescriptor(ClassNode classNode, String fieldName, Class<?> oldClass) {
        if (classNode != null && classNode.fields != null) {
            for (FieldNode field : classNode.fields) {
                if (fieldName.equals(field.name)) {
                    return field.desc;
                }
            }
        }
        if (oldClass != null) {
            for (Class<?> type = oldClass; type != null; type = type.getSuperclass()) {
                try {
                    Field field = type.getDeclaredField(fieldName);
                    return Type.getDescriptor(field.getType());
                } catch (NoSuchFieldException ignored) {
                    // 继续向祖先查找
                } catch (Throwable ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static int countPutField(byte[] bytes, String owner, String fieldName) {
        int[] count = new int[1];
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitFieldInsn(int opcode, String ownerName, String name2,
                                                   String desc) {
                            if (opcode == Opcodes.PUTFIELD && fieldName.equals(name2)) {
                                count[0]++;
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (Throwable ignored) {
            return -1; // 解析失败按 fail-closed
        }
        return count[0];
    }

    private static byte[] classBytesOf(ClassNode classNode, String fieldDescriptor) {
        // ClassNode 不保留原始字节：通过 ClassWriter 重建（仅用于 Nest 扫描的宿主自身）
        try {
            org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
            classNode.accept(writer);
            return writer.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] readResource(ClassLoader loader, String resource) {
        if (loader == null) {
            return null;
        }
        try (InputStream in = loader.getResourceAsStream(resource)) {
            if (in == null) {
                return null;
            }
            return in.readAllBytes();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 参数回溯改写：参数加载替换为 ALOAD 0 + GETFIELD owner.&lt;field&gt;。 */
    private static List<AbstractInsnNode> rewriteInstruction(AbstractInsnNode insn,
                                                             Map<Integer, ParamSource> backtrack,
                                                             String internalName) {
        if (insn instanceof VarInsnNode varInsn) {
            int opcode = varInsn.getOpcode();
            if (opcode >= Opcodes.ILOAD && opcode <= Opcodes.ALOAD) {
                ParamSource source = backtrack.get(varInsn.var);
                if (source != null) {
                    List<AbstractInsnNode> rewritten = new ArrayList<>(2);
                    rewritten.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    rewritten.add(new FieldInsnNode(Opcodes.GETFIELD, internalName,
                            source.field(), source.descriptor()));
                    return rewritten;
                }
            }
        }
        return List.of(insn);
    }

    /** 从改写后的指令序列收集对 this.&lt;dep&gt; 的字段依赖。 */
    private static void collectFieldDependencies(List<AbstractInsnNode> instructions,
                                                 String internalName, Set<String> dependencies) {
        for (AbstractInsnNode insn : instructions) {
            if (insn instanceof FieldInsnNode read
                    && read.getOpcode() == Opcodes.GETFIELD
                    && read.owner.equals(internalName)) {
                dependencies.add(read.name);
            }
        }
    }

    // ------------------------------------------------------------------
    // 符号数据流模拟
    // ------------------------------------------------------------------

    private static final int K_CONST = 0, K_PARAM = 1, K_THIS = 2, K_THISFIELD = 3,
            K_NEWOBJ = 4, K_COMPUTED = 5;

    private static final class Val {
        final int kind;
        final Object value;
        final int instr;
        final String field;

        Val(int kind, Object value, int instr, String field) {
            this.kind = kind;
            this.value = value;
            this.instr = instr;
            this.field = field;
        }

        static Val constant(Object value, int instr) {
            return new Val(K_CONST, value, instr, null);
        }

        static Val computed(int instr) {
            return new Val(K_COMPUTED, null, instr, null);
        }
    }

    private static final class SimResult {
        boolean ok = true;
        String reason;
        int putfieldIndex = -1;
        Val value;
        /** this.<f> = param 赋值（paramSlot → field）。 */
        Map<Integer, String> paramFieldAssignments = new HashMap<>();
        /** 指令索引 → 输入值来源指令索引（反向闭包用）。 */
        Map<Integer, Set<Integer>> inputInstrs = new HashMap<>();
    }

    private static final class SimAbort extends RuntimeException {
        final String reason;

        SimAbort(String reason) {
            super(reason);
            this.reason = reason;
        }
    }

    /**
     * 直线符号模拟；任何结构/白名单违规以 reason 拒绝。
     */
    private static SimResult simulate(MethodNode method, AbstractInsnNode[] insns,
                                       String internalName, String fieldName, String fieldDescriptor,
                                       Class<?> oldClass) {
        SimResult result = new SimResult();
        ArrayDeque<Val> stack = new ArrayDeque<>();
        Map<Integer, Val> locals = new HashMap<>();
        locals.put(0, new Val(K_THIS, null, -1, null));
        int slot = 1;
        for (Type type : Type.getArgumentTypes(method.desc)) {
            locals.put(slot, new Val(K_PARAM, slot, slot, null));
            slot += (type.getSort() == Type.LONG || type.getSort() == Type.DOUBLE) ? 2 : 1;
        }

        for (int i = 0; i < insns.length; i++) {
            AbstractInsnNode insn = insns[i];
            if (insn instanceof LabelNode || insn instanceof LineNumberNode
                    || insn instanceof FrameNode) {
                continue;
            }
            try {
                simulateInstruction(insn, i, stack, locals, result, internalName,
                        fieldName, fieldDescriptor, oldClass);
            } catch (SimAbort abort) {
                result.ok = false;
                result.reason = abort.reason;
                return result;
            }
            if (!result.ok) {
                return result;
            }
        }
        return result;
    }

    private static void simulateInstruction(AbstractInsnNode insn, int index,
                                             ArrayDeque<Val> stack, Map<Integer, Val> locals,
                                             SimResult result, String internalName,
                                             String fieldName, String fieldDescriptor,
                                             Class<?> oldClass) {
        if (insn instanceof VarInsnNode varInsn) {
            simulateVarInsn(varInsn, index, stack, locals, result);
        } else if (insn instanceof IntInsnNode intInsn) {
            if (intInsn.getOpcode() == Opcodes.BIPUSH || intInsn.getOpcode() == Opcodes.SIPUSH) {
                push(stack, Val.constant(intInsn.operand, index), index, result);
            } else {
                throw new SimAbort("unsupported opcode " + intInsn.getOpcode());
            }
        } else if (insn instanceof LdcInsnNode ldc) {
            if (ldc.cst instanceof org.objectweb.asm.Type
                    || ldc.cst instanceof org.objectweb.asm.Handle
                    || ldc.cst instanceof org.objectweb.asm.ConstantDynamic) {
                throw new SimAbort("dynamic constant in slice");
            }
            push(stack, Val.constant(ldc.cst, index), index, result);
        } else if (insn instanceof FieldInsnNode fieldInsn) {
            simulateFieldInsn(fieldInsn, index, stack, result, internalName,
                    fieldName, fieldDescriptor, oldClass);
        } else if (insn instanceof MethodInsnNode call) {
            simulateMethodInsn(call, index, stack, result, internalName);
        } else if (insn instanceof TypeInsnNode typeInsn) {
            if (typeInsn.getOpcode() == Opcodes.NEW) {
                push(stack, new Val(K_NEWOBJ, null, index, null), index, result);
            } else {
                throw new SimAbort("array/cast/instanceof in slice: " + typeInsn.getOpcode());
            }
        } else if (insn instanceof JumpInsnNode || insn instanceof TableSwitchInsnNode
                || insn instanceof LookupSwitchInsnNode) {
            throw new SimAbort("branch crossing slice");
        } else if (insn instanceof IincInsnNode iinc) {
            Val current = locals.get(iinc.var);
            if (current != null && current.kind == K_CONST && current.value instanceof Number number) {
                locals.put(iinc.var, Val.constant(addIncrements(number, iinc.incr), index));
            } else {
                locals.put(iinc.var, Val.computed(index));
            }
        } else if (insn instanceof InsnNode plain) {
            simulatePlainInsn(plain, index, stack, result);
        } else {
            throw new SimAbort("unknown instruction node " + insn.getClass().getSimpleName());
        }
    }

    private static void simulateVarInsn(VarInsnNode varInsn, int index, ArrayDeque<Val> stack,
                                          Map<Integer, Val> locals, SimResult result) {
        int opcode = varInsn.getOpcode();
        if (opcode >= Opcodes.ILOAD && opcode <= Opcodes.ALOAD) {
            Val value = locals.get(varInsn.var);
            if (value == null) {
                throw new SimAbort("load of undefined local " + varInsn.var);
            }
            if (value.kind == K_PARAM) {
                // 参数加载本身产出值：以加载指令索引作为来源，纳入切片闭包（携带参数槽位）
                push(stack, new Val(K_PARAM, value.value, index, null), index, result);
            } else if (value.kind == K_THIS) {
                // this 加载（ALOAD 0）：以加载指令索引作为来源，使 GETFIELD 的 receiver
                // provenance 能通过 popInput 纳入闭包（方案 A：切片自带 ALOAD 0 receiver）
                push(stack, new Val(K_THIS, null, index, null), index, result);
            } else {
                push(stack, value, index, result);
            }
        } else if (opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE) {
            if (stack.isEmpty()) {
                throw new SimAbort("stack underflow at store");
            }
            locals.put(varInsn.var, stack.pop());
        } else if (opcode == Opcodes.RET) {
            throw new SimAbort("ret in slice");
        } else {
            throw new SimAbort("unsupported var opcode " + opcode);
        }
    }

    private static void simulateFieldInsn(FieldInsnNode fieldInsn, int index,
                                           ArrayDeque<Val> stack, SimResult result,
                                           String internalName, String fieldName,
                                           String fieldDescriptor, Class<?> oldClass) {
        int opcode = fieldInsn.getOpcode();
        if (opcode == Opcodes.GETSTATIC) {
            Object resolved = InitFixEffectGate.resolveStaticConstant(fieldInsn.owner,
                    fieldInsn.name, oldClass);
            if (resolved == null) {
                throw new SimAbort("non-constant static read: " + fieldInsn.owner + "."
                        + fieldInsn.name);
            }
            push(stack, Val.constant(resolved, index), index, result);
        } else if (opcode == Opcodes.PUTSTATIC) {
            throw new SimAbort("putstatic in slice");
        } else if (opcode == Opcodes.GETFIELD) {
            if (stack.isEmpty()) {
                throw new SimAbort("stack underflow at getfield");
            }
            // receiver 通过 popInput 弹出，使其 provenance（ALOAD 0 指令索引）纳入闭包
            Val receiver = popInput(stack, index, result);
            if (receiver.kind != K_THIS) {
                throw new SimAbort("getfield on non-this receiver");
            }
            push(stack, new Val(K_THISFIELD, null, index, fieldInsn.name), index, result);
        } else if (opcode == Opcodes.PUTFIELD) {
            if (stack.size() < 2) {
                throw new SimAbort("stack underflow at putfield");
            }
            Val value = stack.pop();
            Val receiver = stack.pop();
            if (receiver.kind != K_THIS) {
                throw new SimAbort("putfield on non-this receiver");
            }
            if (value.kind == K_PARAM) {
                // 记录所有 this.<field> = <param> 赋值（供参数回溯查找不可变来源字段）
                result.paramFieldAssignments.put((Integer) value.value, fieldInsn.name);
            }
            if (fieldName.equals(fieldInsn.name) && fieldDescriptor.equals(fieldInsn.desc)) {
                if (result.putfieldIndex >= 0) {
                    throw new SimAbort("ambiguous multiple writes of field " + fieldName);
                }
                result.putfieldIndex = index;
                result.value = value;
            }
        }
    }

    private static void simulateMethodInsn(MethodInsnNode call, int index, ArrayDeque<Val> stack,
                                            SimResult result, String internalName) {
        Type[] argumentTypes = Type.getArgumentTypes(call.desc);
        Type returnType = Type.getReturnType(call.desc);
        for (int i = 0; i < argumentTypes.length; i++) {
            popInput(stack, index, result);
        }
        Val receiver = null;
        if (call.getOpcode() != Opcodes.INVOKESTATIC) {
            receiver = popInput(stack, index, result);
        }
        String key = call.owner + "." + call.name + call.desc;
        int opcode = call.getOpcode();
        if (opcode == Opcodes.INVOKESTATIC) {
            if (!InitFixEffectGate.isAllowedStaticCall(call.owner, call.name, call.desc)) {
                throw new SimAbort("non-whitelisted static call: " + key);
            }
        } else if (opcode == Opcodes.INVOKESPECIAL) {
            if (!"<init>".equals(call.name)) {
                throw new SimAbort("non-whitelisted special call: " + key);
            }
            if (call.owner.equals(internalName)) {
                throw new SimAbort("this-delegation in root constructor");
            }
            boolean whitelistedCtor = InitFixEffectGate.isAllowedConstructor(call.owner, call.desc);
            if (receiver == null || (receiver.kind != K_NEWOBJ && receiver.kind != K_THIS)
                    || (!whitelistedCtor && receiver.kind != K_THIS)) {
                throw new SimAbort("unsafe constructor call: " + key);
            }
        } else if (opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE) {
            boolean stringBuilderAppend = "java/lang/StringBuilder".equals(call.owner)
                    && call.name.startsWith("append");
            boolean stringBuilderToString = "java/lang/StringBuilder".equals(call.owner)
                    && call.name.equals("toString");
            boolean stringPure = "java/lang/String".equals(call.owner)
                    && InitFixEffectGate.isAllowedInstanceCall(call.owner, call.name, call.desc);
            if (receiver == null) {
                throw new SimAbort("missing receiver for virtual call: " + key);
            }
            if (stringBuilderAppend || stringBuilderToString) {
                // StringBuilder 接收者必须来自切片内 NEW
                if (receiver.kind != K_NEWOBJ) {
                    throw new SimAbort("StringBuilder method on non-NEW receiver: " + key);
                }
            } else if (!stringPure) {
                // String 纯方法：接收者为常量/this 字段/参数（String 类型）均可
                if (receiver.kind != K_CONST && receiver.kind != K_THISFIELD && receiver.kind != K_PARAM) {
                    throw new SimAbort("non-whitelisted virtual call on unknown receiver: " + key);
                }
            }
            if (returnType.getSort() != Type.VOID) {
                if (stringBuilderAppend) {
                    // append 返回 StringBuilder 本身（同一 NEW 对象）
                    push(stack, receiver, index, result);
                } else {
                    push(stack, Val.computed(index), index, result);
                }
            }
            return;
        } else {
            throw new SimAbort("unknown invocation opcode " + opcode);
        }
        if (returnType.getSort() != Type.VOID) {
            push(stack, Val.computed(index), index, result);
        }
    }

    private static void simulatePlainInsn(InsnNode insn, int index, ArrayDeque<Val> stack,
                                           SimResult result) {
        switch (insn.getOpcode()) {
            case Opcodes.NOP -> {
            }
            case Opcodes.ACONST_NULL -> push(stack, Val.constant(null, index), index, result);
            case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
                 Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5 ->
                    push(stack, Val.constant(insn.getOpcode() - Opcodes.ICONST_0, index), index, result);
            case Opcodes.LCONST_0, Opcodes.LCONST_1 ->
                    push(stack, Val.constant(insn.getOpcode() - Opcodes.LCONST_0, index), index, result);
            case Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2 ->
                    push(stack, Val.constant(insn.getOpcode() - Opcodes.FCONST_0, index), index, result);
            case Opcodes.DCONST_0, Opcodes.DCONST_1 ->
                    push(stack, Val.constant(insn.getOpcode() - Opcodes.DCONST_0, index), index, result);
            case Opcodes.POP, Opcodes.POP2 -> popInput(stack, index, result);
            case Opcodes.DUP -> {
                Val top = stack.peek();
                push(stack, top, index, result);
            }
            case Opcodes.DUP_X1 -> {
                Val v1 = stack.pop();
                Val v2 = stack.pop();
                push(stack, v1, index, result);
                push(stack, v2, index, result);
                push(stack, v1, index, result);
            }
            case Opcodes.DUP_X2 -> {
                Val v1 = stack.pop();
                Val v2 = stack.pop();
                Val v3 = stack.pop();
                push(stack, v1, index, result);
                push(stack, v3, index, result);
                push(stack, v2, index, result);
                push(stack, v1, index, result);
            }
            case Opcodes.DUP2 -> {
                Val v1 = stack.pop();
                if (isWide(v1)) {
                    push(stack, v1, index, result);
                    push(stack, v1, index, result);
                } else {
                    Val v2 = stack.pop();
                    push(stack, v2, index, result);
                    push(stack, v1, index, result);
                    push(stack, v2, index, result);
                    push(stack, v1, index, result);
                }
            }
            case Opcodes.DUP2_X1 -> {
                Val v1 = stack.pop();
                if (isWide(v1)) {
                    Val v2 = stack.pop();
                    push(stack, v1, index, result);
                    push(stack, v2, index, result);
                    push(stack, v1, index, result);
                } else {
                    Val v2 = stack.pop();
                    Val v3 = stack.pop();
                    push(stack, v2, index, result);
                    push(stack, v1, index, result);
                    push(stack, v3, index, result);
                    push(stack, v2, index, result);
                    push(stack, v1, index, result);
                }
            }
            case Opcodes.DUP2_X2 -> {
                Val v1 = stack.pop();
                if (isWide(v1)) {
                    Val v2 = stack.pop();
                    if (isWide(v2)) {
                        push(stack, v1, index, result);
                        push(stack, v2, index, result);
                        push(stack, v1, index, result);
                    } else {
                        Val v3 = stack.pop();
                        push(stack, v1, index, result);
                        push(stack, v3, index, result);
                        push(stack, v2, index, result);
                        push(stack, v1, index, result);
                    }
                } else {
                    Val v2 = stack.pop();
                    Val v3 = stack.pop();
                    if (isWide(v3)) {
                        push(stack, v2, index, result);
                        push(stack, v1, index, result);
                        push(stack, v3, index, result);
                        push(stack, v2, index, result);
                        push(stack, v1, index, result);
                    } else {
                        Val v4 = stack.pop();
                        push(stack, v2, index, result);
                        push(stack, v1, index, result);
                        push(stack, v4, index, result);
                        push(stack, v3, index, result);
                        push(stack, v2, index, result);
                        push(stack, v1, index, result);
                    }
                }
            }
            case Opcodes.SWAP -> {
                Val v1 = stack.pop();
                Val v2 = stack.pop();
                push(stack, v1, index, result);
                push(stack, v2, index, result);
            }
            case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IDIV, Opcodes.IREM,
                 Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR, Opcodes.IAND, Opcodes.IOR,
                 Opcodes.IXOR -> binaryInt(insn.getOpcode(), index, stack, result);
            case Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LDIV, Opcodes.LREM,
                 Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR, Opcodes.LAND, Opcodes.LOR,
                 Opcodes.LXOR -> binaryLong(insn.getOpcode(), index, stack, result);
            case Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM,
                 Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM -> {
                popInput(stack, index, result);
                popInput(stack, index, result);
                push(stack, Val.computed(index), index, result);
            }
            case Opcodes.INEG, Opcodes.LNEG, Opcodes.FNEG, Opcodes.DNEG -> {
                popInput(stack, index, result);
                push(stack, Val.computed(index), index, result);
            }
            case Opcodes.I2L, Opcodes.I2F, Opcodes.I2D, Opcodes.L2I, Opcodes.L2F, Opcodes.L2D,
                 Opcodes.F2I, Opcodes.F2L, Opcodes.F2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F,
                 Opcodes.I2B, Opcodes.I2C, Opcodes.I2S -> {
                popInput(stack, index, result);
                push(stack, Val.computed(index), index, result);
            }
            case Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN,
                 Opcodes.ARETURN, Opcodes.RETURN -> {
            }
            case Opcodes.ATHROW -> throw new SimAbort("athrow in slice");
            case Opcodes.MONITORENTER, Opcodes.MONITOREXIT -> throw new SimAbort("monitor in slice");
            default -> throw new SimAbort("unsupported opcode " + insn.getOpcode());
        }
    }

    private static boolean isWide(Val value) {
        return value.kind == K_CONST
                && (value.value instanceof Long || value.value instanceof Double);
    }

    private static void binaryInt(int opcode, int index, ArrayDeque<Val> stack, SimResult result) {
        Val b = popInput(stack, index, result);
        Val a = popInput(stack, index, result);
        if (a.kind == K_CONST && b.kind == K_CONST && a.value instanceof Integer ai
                && b.value instanceof Integer bi) {
            push(stack, Val.constant(intBinary(opcode, ai, bi), index), index, result);
        } else {
            push(stack, Val.computed(index), index, result);
        }
    }

    private static int intBinary(int opcode, int a, int b) {
        return switch (opcode) {
            case Opcodes.IADD -> a + b;
            case Opcodes.ISUB -> a - b;
            case Opcodes.IMUL -> a * b;
            case Opcodes.IDIV -> b == 0 ? 0 : a / b;
            case Opcodes.IREM -> b == 0 ? 0 : a % b;
            case Opcodes.ISHL -> a << (b & 0x1f);
            case Opcodes.ISHR -> a >> (b & 0x1f);
            case Opcodes.IUSHR -> a >>> (b & 0x1f);
            case Opcodes.IAND -> a & b;
            case Opcodes.IOR -> a | b;
            case Opcodes.IXOR -> a ^ b;
            default -> 0;
        };
    }

    private static void binaryLong(int opcode, int index, ArrayDeque<Val> stack, SimResult result) {
        Val b = popInput(stack, index, result);
        Val a = popInput(stack, index, result);
        if (a.kind == K_CONST && b.kind == K_CONST && a.value instanceof Long al
                && b.value instanceof Long bl) {
            push(stack, Val.constant(longBinary(opcode, al, bl), index), index, result);
        } else {
            push(stack, Val.computed(index), index, result);
        }
    }

    private static long longBinary(int opcode, long a, long b) {
        return switch (opcode) {
            case Opcodes.LADD -> a + b;
            case Opcodes.LSUB -> a - b;
            case Opcodes.LMUL -> a * b;
            case Opcodes.LDIV -> b == 0 ? 0 : a / b;
            case Opcodes.LREM -> b == 0 ? 0 : a % b;
            case Opcodes.LSHL -> a << (b & 0x3f);
            case Opcodes.LSHR -> a >> (b & 0x3f);
            case Opcodes.LUSHR -> a >>> (b & 0x3f);
            case Opcodes.LAND -> a & b;
            case Opcodes.LOR -> a | b;
            case Opcodes.LXOR -> a ^ b;
            default -> 0L;
        };
    }

    private static Val popInput(ArrayDeque<Val> stack, int index, SimResult result) {
        Val value = stack.pop();
        if (value.instr >= 0) {
            result.inputInstrs.computeIfAbsent(index, k -> new HashSet<>()).add(value.instr);
        }
        return value;
    }

    private static void push(ArrayDeque<Val> stack, Val value, int index, SimResult result) {
        stack.push(value);
    }

    /** 从赋值值的 provenance 反向求闭包（BFS over inputInstrs）。 */
    private static Set<Integer> computeClosure(Map<Integer, Set<Integer>> inputInstrs, Val value) {
        Set<Integer> closure = new LinkedHashSet<>();
        if (value == null || value.instr < 0) {
            return closure;
        }
        ArrayDeque<Integer> pending = new ArrayDeque<>();
        pending.push(value.instr);
        while (!pending.isEmpty()) {
            int current = pending.pop();
            if (closure.add(current)) {
                Set<Integer> inputs = inputInstrs.get(current);
                if (inputs != null) {
                    pending.addAll(inputs);
                }
            }
        }
        return closure;
    }

    /**
     * 指纹：opcode + 操作数的稳定哈希（SHA-256 前 8 字节十六进制）。
     */
    private static String fingerprint(List<AbstractInsnNode> instructions) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (AbstractInsnNode insn : instructions) {
                digest.update((insn.getOpcode() + ":").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                if (insn instanceof VarInsnNode varInsn) {
                    digest.update(("v" + varInsn.var).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } else if (insn instanceof IntInsnNode intInsn) {
                    digest.update(("i" + intInsn.operand).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } else if (insn instanceof LdcInsnNode ldc) {
                    digest.update(("c" + String.valueOf(ldc.cst)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } else if (insn instanceof FieldInsnNode fieldInsn) {
                    digest.update((fieldInsn.owner + "." + fieldInsn.name + fieldInsn.desc)
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } else if (insn instanceof MethodInsnNode call) {
                    digest.update((call.owner + "." + call.name + call.desc)
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } else if (insn instanceof TypeInsnNode typeInsn) {
                    digest.update(("t" + typeInsn.desc).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            }
            byte[] bytes = digest.digest();
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", bytes[i]));
            }
            return hex.toString();
        } catch (Exception ignored) {
            return Integer.toHexString(System.identityHashCode(instructions));
        }
    }

    private static Object addIncrements(Number value, int increment) {
        if (value instanceof Integer v) {
            return v + increment;
        }
        if (value instanceof Long v) {
            return v + increment;
        }
        return value.doubleValue() + increment;
    }
}
