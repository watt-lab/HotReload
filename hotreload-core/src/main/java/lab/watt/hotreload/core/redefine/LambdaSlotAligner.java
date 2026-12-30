package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lambda 实现方法槽位对齐与孤儿兜底。
 *
 * <p>javac 按出现顺序把同一宿主类里的 lambda 实现方法命名为 {@code lambda$method$0},
 * {@code lambda$method$1}…。删除/插入 lambda 后序号会顺移，而 JVM 中已经链接的
 * {@code invokedynamic} 调用点仍指向旧方法名。本类在提交前把新字节里的 lambda 实现方法
 * 重命名回旧槽位名，并同步改写新字节中的方法句柄引用：</p>
 * <ul>
 *   <li>先按「同名同描述符且指令指纹相同」恒等匹配；</li>
 *   <li>再按「同描述符且指令指纹相同」唯一匹配（处理序号顺移）；</li>
 *   <li>最后按「同名同描述符」兜底匹配（处理同一槽位仅方法体变化）；</li>
 *   <li>旧槽位在新类里找不到实现时生成返回默认值的兜底桩方法，避免旧调用点
 *       {@code NoSuchMethodError} / 主循环每帧报错；</li>
 *   <li>映射有歧义、缺少旧字节无法判定、或重写失败时保守跳过该类并提示重启。</li>
 * </ul>
 *
 * <p>纯字节码工具（ASM core），不依赖 Instrumentation，便于单测。</p>
 */
final class LambdaSlotAligner {

    private static final String RESTART_SUFFIX = "，已跳过该类的重定义，请重启应用";

    private LambdaSlotAligner() {
    }

    /**
     * 对齐结果：成功时可能返回原字节或改写后的字节；失败时 {@link #skipped()} 为 true。
     */
    static final class Outcome {
        private final byte[] bytes;
        private final boolean skipped;
        private final String hint;

        private Outcome(byte[] bytes, boolean skipped, String hint) {
            this.bytes = bytes;
            this.skipped = skipped;
            this.hint = hint;
        }

        static Outcome unchanged(byte[] bytes) {
            return new Outcome(bytes, false, null);
        }

        static Outcome rewritten(byte[] bytes) {
            return new Outcome(bytes, false, null);
        }

        static Outcome skipped(String hint) {
            return new Outcome(null, true, hint);
        }

        byte[] bytes() {
            return bytes;
        }

        boolean skipped() {
            return skipped;
        }

        String hint() {
            return hint;
        }
    }

    /**
     * 执行槽位对齐。
     *
     * @param hostClassName 宿主类名（点分）
     * @param oldBytes      旧类字节；无法从类加载器读到与旧结构一致的字节时传 null
     * @param oldStructure  旧类反射结构快照（轨迹兜底识别旧 lambda 槽位用，可为 null）
     * @param newBytes      新类字节
     */
    static Outcome align(String hostClassName, byte[] oldBytes,
                         AnonymousClassDriftResolver.ClassStructure oldStructure, byte[] newBytes) {
        if (hostClassName == null || newBytes == null) {
            return Outcome.unchanged(newBytes);
        }
        String hostInternal = hostClassName.replace('.', '/');
        ParsedClass newParsed;
        try {
            newParsed = parseClass(hostInternal, newBytes);
        } catch (Throwable t) {
            return Outcome.skipped(hostClassName + ": 解析新类 Lambda 槽位失败（" + t + "）" + RESTART_SUFFIX);
        }
        List<Slot> newSlots = lambdaSlots(newParsed);

        boolean haveOldBodies = false;
        List<Slot> oldSlots = null;
        if (oldBytes != null && oldStructure != null) {
            AnonymousClassDriftResolver.ClassStructure parsedOld = AnonymousClassDriftResolver.parse(oldBytes);
            if (parsedOld != null && parsedOld.equals(oldStructure)) {
                try {
                    ParsedClass oldParsed = parseClass(hostInternal, oldBytes);
                    oldSlots = lambdaSlots(oldParsed);
                    haveOldBodies = true;
                } catch (Throwable t) {
                    return Outcome.skipped(hostClassName + ": 解析旧类 Lambda 槽位失败（" + t + "）"
                            + RESTART_SUFFIX);
                }
            }
        }
        if (oldSlots == null) {
            if (oldStructure == null) {
                return Outcome.unchanged(newBytes);
            }
            oldSlots = slotsFromStructure(oldStructure);
        }

        if (oldSlots.isEmpty() && newSlots.isEmpty()) {
            return Outcome.unchanged(newBytes);
        }

        if (!haveOldBodies) {
            // 没有旧方法体指纹时，只有新旧槽位名/描述符完全一致才能确认没有顺移
            Set<String> oldKeys = slotKeys(oldSlots);
            Set<String> newKeys = slotKeys(newSlots);
            if (oldKeys.equals(newKeys)) {
                return Outcome.unchanged(newBytes);
            }
            String hint = hostClassName + ": 无法读取旧类 Lambda 实现字节码，无法确认槽位映射（旧槽位 "
                    + oldKeys + "，新槽位 " + newKeys + "）" + RESTART_SUFFIX;
            HotReloadLog.warn(hint);
            return Outcome.skipped(hint);
        }

        // 旧槽位 -> 新 lambda 方法
        boolean[] oldMatched = new boolean[oldSlots.size()];
        boolean[] newMatched = new boolean[newSlots.size()];
        Slot[] newFinalSlotForOld = new Slot[oldSlots.size()];

        // 1) 同名同描述符且指纹相同
        for (int i = 0; i < oldSlots.size(); i++) {
            Slot oldSlot = oldSlots.get(i);
            for (int j = 0; j < newSlots.size(); j++) {
                if (newMatched[j]) {
                    continue;
                }
                Slot newSlot = newSlots.get(j);
                if (oldSlot.name.equals(newSlot.name) && oldSlot.desc.equals(newSlot.desc)
                        && safeEquals(oldSlot.fingerprint, newSlot.fingerprint)) {
                    oldMatched[i] = true;
                    newMatched[j] = true;
                    newFinalSlotForOld[i] = newSlot;
                    break;
                }
            }
        }

        // 2) 按描述符 + 指令指纹唯一匹配
        Map<String, List<Integer>> oldGroups = new LinkedHashMap<>();
        Map<String, List<Integer>> newGroups = new LinkedHashMap<>();
        for (int i = 0; i < oldSlots.size(); i++) {
            if (!oldMatched[i]) {
                oldGroups.computeIfAbsent(fpGroupKey(oldSlots.get(i)), k -> new ArrayList<>()).add(i);
            }
        }
        for (int j = 0; j < newSlots.size(); j++) {
            if (!newMatched[j]) {
                newGroups.computeIfAbsent(fpGroupKey(newSlots.get(j)), k -> new ArrayList<>()).add(j);
            }
        }
        for (Map.Entry<String, List<Integer>> entry : oldGroups.entrySet()) {
            List<Integer> olds = entry.getValue();
            List<Integer> news = newGroups.get(entry.getKey());
            if (news == null || news.isEmpty()) {
                continue;
            }
            if (olds.size() == 1 && news.size() == 1) {
                int i = olds.get(0);
                int j = news.get(0);
                oldMatched[i] = true;
                newMatched[j] = true;
                newFinalSlotForOld[i] = newSlots.get(j);
            } else {
                String reason = "指纹相同但候选不唯一（旧 " + oldSlots.size() + " 槽位/新 " + newSlots.size()
                        + " 槽位，分组 " + olds.size() + " 对 " + news.size() + "）";
                String hint = hostClassName + ": Lambda 槽位映射有歧义：" + reason + RESTART_SUFFIX;
                HotReloadLog.warn(hint);
                return Outcome.skipped(hint);
            }
        }

        // 3) 同名同描述符兜底（同一槽位仅方法体变化）
        for (int i = 0; i < oldSlots.size(); i++) {
            if (oldMatched[i]) {
                continue;
            }
            Slot oldSlot = oldSlots.get(i);
            for (int j = 0; j < newSlots.size(); j++) {
                if (newMatched[j]) {
                    continue;
                }
                Slot newSlot = newSlots.get(j);
                if (oldSlot.name.equals(newSlot.name) && oldSlot.desc.equals(newSlot.desc)) {
                    oldMatched[i] = true;
                    newMatched[j] = true;
                    newFinalSlotForOld[i] = newSlot;
                    break;
                }
            }
        }

        // 3.5) 孤儿槽位若与已匹配的新实现指纹完全相同，说明多旧槽位争抢同一实现，保守跳过
        for (int i = 0; i < oldSlots.size(); i++) {
            if (oldMatched[i]) {
                continue;
            }
            Slot orphan = oldSlots.get(i);
            for (int j = 0; j < newSlots.size(); j++) {
                if (!newMatched[j]) {
                    continue;
                }
                Slot matchedNew = newSlots.get(j);
                if (orphan.desc.equals(matchedNew.desc)
                        && safeEquals(orphan.fingerprint, matchedNew.fingerprint)) {
                    String hint = hostClassName + ": Lambda 旧槽位 " + orphan.name + orphan.desc
                            + " 与新实现 " + matchedNew.name + " 指纹相同但无法唯一归属" + RESTART_SUFFIX;
                    HotReloadLog.warn(hint);
                    return Outcome.skipped(hint);
                }
            }
        }

        // 4) 计算最终方法名与兜底桩
        List<Slot> stubs = new ArrayList<>();
        Set<String> usedKeys = new LinkedHashSet<>();
        // 所有旧槽位名都会被占用：被新方法改名占用，或由兜底桩占用
        for (Slot oldSlot : oldSlots) {
            usedKeys.add(oldSlot.key());
        }
        // 新字节里的非 lambda 方法名同样不能被占用
        for (Slot method : newParsed.methods.values()) {
            if (!method.isLambdaCandidate(newParsed.handleTargets)) {
                usedKeys.add(method.key());
            }
        }

        Map<String, String> renameByKey = new LinkedHashMap<>();
        Set<String> pairedFinalKeys = new HashSet<>();
        for (int i = 0; i < oldSlots.size(); i++) {
            Slot oldSlot = oldSlots.get(i);
            if (!oldMatched[i]) {
                // 旧槽位是孤儿：生成兜底桩
                if (!stubsHasKey(stubs, oldSlot.key()) && !pairedFinalKeys.contains(oldSlot.key())) {
                    stubs.add(oldSlot);
                }
                continue;
            }
            Slot newSlot = newFinalSlotForOld[i];
            String expectedKey = oldSlot.key();
            if (newParsed.hasNonLambdaMethod(expectedKey)) {
                String hint = hostClassName + ": Lambda 槽位 " + oldSlot.name + oldSlot.desc
                        + " 与新类普通方法冲突" + RESTART_SUFFIX;
                HotReloadLog.warn(hint);
                return Outcome.skipped(hint);
            }
            pairedFinalKeys.add(expectedKey);
            if (!expectedKey.equals(newSlot.key())) {
                renameByKey.put(newSlot.key(), oldSlot.name);
            }
        }
        for (Slot stub : stubs) {
            if (newParsed.hasNonLambdaMethod(stub.key())) {
                String hint = hostClassName + ": 旧 Lambda 槽位 " + stub.name + stub.desc
                        + " 与新类普通方法冲突，无法生成兜底桩" + RESTART_SUFFIX;
                HotReloadLog.warn(hint);
                return Outcome.skipped(hint);
            }
        }

        // 5) 未匹配的新 lambda（新增 lambda）：确保最终方法名不与其它方法冲突
        int renameCounter = 0;
        for (int j = 0; j < newSlots.size(); j++) {
            if (newMatched[j]) {
                continue;
            }
            Slot newSlot = newSlots.get(j);
            String finalName = newSlot.name;
            while (usedKeys.contains(key(finalName, newSlot.desc))
                    || newParsed.hasNonLambdaMethod(key(finalName, newSlot.desc))) {
                finalName = newSlot.name + "$hr" + renameCounter++;
            }
            usedKeys.add(key(finalName, newSlot.desc));
            if (!finalName.equals(newSlot.name)) {
                renameByKey.put(newSlot.key(), finalName);
            }
        }

        if (renameByKey.isEmpty() && stubs.isEmpty()) {
            return Outcome.unchanged(newBytes);
        }

        try {
            byte[] rewritten = rewrite(newBytes, hostInternal, renameByKey, stubs);
            return Outcome.rewritten(rewritten);
        } catch (Throwable t) {
            String hint = hostClassName + ": Lambda 槽位重写失败（" + t + "）" + RESTART_SUFFIX;
            HotReloadLog.warn(hint, t);
            return Outcome.skipped(hint);
        }
    }

    private static boolean stubsHasKey(List<Slot> stubs, String key) {
        for (Slot stub : stubs) {
            if (stub.key().equals(key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean safeEquals(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    private static String fpGroupKey(Slot slot) {
        return slot.desc + '\0' + (slot.fingerprint == null ? "" : slot.fingerprint);
    }

    private static Set<String> slotKeys(List<Slot> slots) {
        Set<String> keys = new LinkedHashSet<>();
        for (Slot slot : slots) {
            keys.add(slot.key());
        }
        return keys;
    }

    // ------------------------------------------------------------------
    // 字节码解析：方法、lambda 句柄、指令指纹
    // ------------------------------------------------------------------

    private static String key(String name, String desc) {
        return name + '\0' + desc;
    }

    private static final class Slot {
        final String name;
        final String desc;
        final int access;
        final String fingerprint;

        Slot(String name, String desc, int access, String fingerprint) {
            this.name = name;
            this.desc = desc;
            this.access = access;
            this.fingerprint = fingerprint;
        }

        String key() {
            return LambdaSlotAligner.key(name, desc);
        }

        boolean isLambdaCandidate(Set<String> handleTargets) {
            if (name.startsWith("lambda$")) {
                return true;
            }
            if (name.startsWith("<")) {
                return false;
            }
            return (access & Opcodes.ACC_SYNTHETIC) != 0 && handleTargets.contains(key());
        }
    }

    private static final class ParsedClass {
        final Map<String, Slot> methods = new LinkedHashMap<>();
        final Set<String> handleTargets = new HashSet<>();

        boolean hasNonLambdaMethod(String methodKey) {
            Slot method = methods.get(methodKey);
            return method != null && !method.isLambdaCandidate(handleTargets);
        }
    }

    private static ParsedClass parseClass(String hostInternal, byte[] bytes) {
        ParsedClass parsed = new ParsedClass();
        ClassReader reader = new ClassReader(bytes);
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                boolean candidate = name.startsWith("lambda$") || (access & Opcodes.ACC_SYNTHETIC) != 0;
                StringBuilder tokens = candidate ? new StringBuilder(descriptor).append('|') : null;
                ScanMethodVisitor visitor = new ScanMethodVisitor(hostInternal, parsed.handleTargets, tokens);
                visitor.setOnFinish(() -> {
                    String fingerprint = tokens == null ? null : sha256(tokens.toString());
                    parsed.methods.put(key(name, descriptor),
                            new Slot(name, descriptor, access, fingerprint));
                });
                return visitor;
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return parsed;
    }

    private static List<Slot> lambdaSlots(ParsedClass parsed) {
        List<Slot> slots = new ArrayList<>();
        for (Slot method : parsed.methods.values()) {
            if (method.isLambdaCandidate(parsed.handleTargets)) {
                slots.add(method);
            }
        }
        return slots;
    }

    private static List<Slot> slotsFromStructure(AnonymousClassDriftResolver.ClassStructure structure) {
        List<Slot> slots = new ArrayList<>();
        if (structure == null) {
            return slots;
        }
        for (String entry : structure.methods()) {
            boolean isStatic = entry.endsWith(":static");
            String raw = isStatic ? entry.substring(0, entry.length() - ":static".length()) : entry;
            int paren = raw.indexOf('(');
            if (paren <= 0) {
                continue;
            }
            String name = raw.substring(0, paren);
            if (!name.startsWith("lambda$")) {
                continue;
            }
            String desc = raw.substring(paren);
            int access = Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC
                    | (isStatic ? Opcodes.ACC_STATIC : 0);
            slots.add(new Slot(name, desc, access, null));
        }
        return slots;
    }

    private static final class ScanMethodVisitor extends MethodVisitor {

        private final String hostInternal;
        private final Set<String> handleTargets;
        private final StringBuilder tokens;
        private final Map<Label, Integer> labelIds = new HashMap<>();
        private int nextLabelId;
        private Runnable onFinish;

        ScanMethodVisitor(String hostInternal, Set<String> handleTargets, StringBuilder tokens) {
            super(Opcodes.ASM9);
            this.hostInternal = hostInternal;
            this.handleTargets = handleTargets;
            this.tokens = tokens;
        }

        void setOnFinish(Runnable onFinish) {
            this.onFinish = onFinish;
        }

        private void token(String token) {
            if (tokens != null) {
                tokens.append(token).append(';');
            }
        }

        @Override
        public void visitInsn(int opcode) {
            token("i" + opcode);
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            token("ii" + opcode + ":" + operand);
        }

        @Override
        public void visitVarInsn(int opcode, int varIndex) {
            token("v" + opcode + ":" + varIndex);
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            token("t" + opcode + ":" + type);
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            token("f" + opcode + ":" + owner + ":" + name + ":" + descriptor);
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            token("m" + opcode + ":" + owner + ":" + name + ":" + descriptor);
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle,
                                           Object... bootstrapMethodArguments) {
            inspectHandle(bootstrapMethodHandle);
            StringBuilder argsToken = new StringBuilder("d").append(name).append(':').append(descriptor)
                    .append(':').append(canonical(bootstrapMethodHandle));
            if (bootstrapMethodArguments != null) {
                for (Object arg : bootstrapMethodArguments) {
                    inspectConstant(arg);
                    argsToken.append(':').append(canonical(arg));
                }
            }
            token(argsToken.toString());
        }

        @Override
        public void visitLdcInsn(Object value) {
            inspectConstant(value);
            token("c" + canonical(value));
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            token("j" + opcode + ":" + labelId(label));
        }

        @Override
        public void visitLabel(Label label) {
            token("L" + labelId(label));
        }

        @Override
        public void visitIincInsn(int varIndex, int increment) {
            token("inc" + varIndex + ":" + increment);
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
            token("ts" + min + ":" + max + ":" + labelId(dflt) + ":" + labelIds(labels));
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
            token("ls" + labelId(dflt) + ":" + Arrays.toString(keys) + ":" + labelIds(labels));
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            token("ma" + descriptor + ":" + numDimensions);
        }

        @Override
        public void visitEnd() {
            try {
                super.visitEnd();
            } finally {
                if (onFinish != null) {
                    onFinish.run();
                }
            }
        }

        private int labelId(Label label) {
            return labelIds.computeIfAbsent(label, k -> nextLabelId++);
        }

        private String labelIds(Label[] labels) {
            StringBuilder out = new StringBuilder();
            if (labels != null) {
                for (int i = 0; i < labels.length; i++) {
                    if (i > 0) {
                        out.append(',');
                    }
                    out.append(labelId(labels[i]));
                }
            }
            return out.toString();
        }

        private void inspectConstant(Object value) {
            if (value instanceof Handle handle) {
                inspectHandle(handle);
            } else if (value instanceof ConstantDynamic dynamic) {
                inspectHandle(dynamic.getBootstrapMethod());
                for (int i = 0; i < dynamic.getBootstrapMethodArgumentCount(); i++) {
                    inspectConstant(dynamic.getBootstrapMethodArgument(i));
                }
            }
        }

        private void inspectHandle(Handle handle) {
            if (handle == null) {
                return;
            }
            if (handle.getTag() >= Opcodes.H_INVOKEVIRTUAL
                    && hostInternal.equals(handle.getOwner())) {
                handleTargets.add(key(handle.getName(), handle.getDesc()));
            }
        }
    }

    private static String canonical(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Handle handle) {
            return "H" + handle.getTag() + ":" + handle.getOwner() + ":" + handle.getName()
                    + ":" + handle.getDesc() + ":" + handle.isInterface();
        }
        if (value instanceof ConstantDynamic dynamic) {
            StringBuilder out = new StringBuilder("CD:").append(dynamic.getName()).append(':')
                    .append(dynamic.getDescriptor()).append(':').append(canonical(dynamic.getBootstrapMethod()));
            for (int i = 0; i < dynamic.getBootstrapMethodArgumentCount(); i++) {
                out.append(':').append(canonical(dynamic.getBootstrapMethodArgument(i)));
            }
            return out.toString();
        }
        if (value instanceof Type type) {
            return "T" + type.getDescriptor();
        }
        return String.valueOf(value.getClass().getSimpleName()) + ":" + value;
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                out.append(Character.forDigit((b >>> 4) & 0xF, 16));
                out.append(Character.forDigit(b & 0xF, 16));
            }
            return out.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    // ------------------------------------------------------------------
    // 字节码重写：方法声明改名、方法句柄同步、插入兜底桩
    // ------------------------------------------------------------------

    private static byte[] rewrite(byte[] newBytes, String hostInternal, Map<String, String> renameByKey,
                                  List<Slot> stubs) {
        ClassReader reader = new ClassReader(newBytes);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new AlignClassVisitor(writer, hostInternal, renameByKey, stubs), 0);
        return writer.toByteArray();
    }

    private static final class AlignClassVisitor extends ClassVisitor {

        private final String hostInternal;
        private final Map<String, String> renameByKey;
        private final List<Slot> stubs;

        AlignClassVisitor(ClassVisitor delegate, String hostInternal, Map<String, String> renameByKey,
                          List<Slot> stubs) {
            super(Opcodes.ASM9, delegate);
            this.hostInternal = hostInternal;
            this.renameByKey = renameByKey;
            this.stubs = stubs;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                         String[] exceptions) {
            String mappedName = renameByKey.getOrDefault(key(name, descriptor), name);
            MethodVisitor visitor = super.visitMethod(access, mappedName, descriptor, signature, exceptions);
            return visitor == null ? null
                    : new AlignMethodVisitor(visitor, hostInternal, renameByKey);
        }

        @Override
        public void visitEnd() {
            for (Slot stub : stubs) {
                emitStub(stub);
            }
            super.visitEnd();
        }

        private void emitStub(Slot stub) {
            int access = (stub.access & ~(Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE))
                    | Opcodes.ACC_SYNTHETIC;
            if ((access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_PRIVATE)) == 0) {
                access |= Opcodes.ACC_PRIVATE;
            }
            Type returnType = Type.getReturnType(stub.desc);
            int maxLocals = (access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
            for (Type arg : Type.getArgumentTypes(stub.desc)) {
                maxLocals += arg.getSize();
            }
            MethodVisitor mv = cv.visitMethod(access, stub.name, stub.desc, null, null);
            mv.visitCode();
            switch (returnType.getSort()) {
                case Type.VOID:
                    mv.visitInsn(Opcodes.RETURN);
                    mv.visitMaxs(0, maxLocals);
                    break;
                case Type.BOOLEAN:
                case Type.BYTE:
                case Type.CHAR:
                case Type.SHORT:
                case Type.INT:
                    mv.visitInsn(Opcodes.ICONST_0);
                    mv.visitInsn(Opcodes.IRETURN);
                    mv.visitMaxs(1, maxLocals);
                    break;
                case Type.LONG:
                    mv.visitInsn(Opcodes.LCONST_0);
                    mv.visitInsn(Opcodes.LRETURN);
                    mv.visitMaxs(2, maxLocals);
                    break;
                case Type.FLOAT:
                    mv.visitInsn(Opcodes.FCONST_0);
                    mv.visitInsn(Opcodes.FRETURN);
                    mv.visitMaxs(1, maxLocals);
                    break;
                case Type.DOUBLE:
                    mv.visitInsn(Opcodes.DCONST_0);
                    mv.visitInsn(Opcodes.DRETURN);
                    mv.visitMaxs(2, maxLocals);
                    break;
                default:
                    mv.visitInsn(Opcodes.ACONST_NULL);
                    mv.visitInsn(Opcodes.ARETURN);
                    mv.visitMaxs(1, maxLocals);
                    break;
            }
            mv.visitEnd();
        }
    }

    private static final class AlignMethodVisitor extends MethodVisitor {

        private final String hostInternal;
        private final Map<String, String> renameByKey;

        AlignMethodVisitor(MethodVisitor delegate, String hostInternal, Map<String, String> renameByKey) {
            super(Opcodes.ASM9, delegate);
            this.hostInternal = hostInternal;
            this.renameByKey = renameByKey;
        }

        private String mapMethodName(String owner, String name, String descriptor) {
            if (!hostInternal.equals(owner)) {
                return name;
            }
            return renameByKey.getOrDefault(key(name, descriptor), name);
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            super.visitMethodInsn(opcode, owner, mapMethodName(owner, name, descriptor), descriptor, isInterface);
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle,
                                           Object... bootstrapMethodArguments) {
            super.visitInvokeDynamicInsn(name, descriptor, mapHandle(bootstrapMethodHandle),
                    mapConstants(bootstrapMethodArguments));
        }

        @Override
        public void visitLdcInsn(Object value) {
            super.visitLdcInsn(mapConstant(value));
        }

        private Object[] mapConstants(Object[] values) {
            if (values == null) {
                return null;
            }
            Object[] mapped = new Object[values.length];
            for (int i = 0; i < values.length; i++) {
                mapped[i] = mapConstant(values[i]);
            }
            return mapped;
        }

        private Object mapConstant(Object value) {
            if (value instanceof Handle handle) {
                return mapHandle(handle);
            }
            if (value instanceof ConstantDynamic dynamic) {
                int count = dynamic.getBootstrapMethodArgumentCount();
                Object[] args = new Object[count];
                for (int i = 0; i < count; i++) {
                    args[i] = mapConstant(dynamic.getBootstrapMethodArgument(i));
                }
                return new ConstantDynamic(dynamic.getName(), dynamic.getDescriptor(),
                        mapHandle(dynamic.getBootstrapMethod()), args);
            }
            return value;
        }

        private Handle mapHandle(Handle handle) {
            if (handle == null) {
                return null;
            }
            if (handle.getTag() >= Opcodes.H_INVOKEVIRTUAL && hostInternal.equals(handle.getOwner())) {
                String mappedName = mapMethodName(handle.getOwner(), handle.getName(), handle.getDesc());
                if (!mappedName.equals(handle.getName())) {
                    return new Handle(handle.getTag(), handle.getOwner(), mappedName, handle.getDesc(),
                            handle.isInterface());
                }
            }
            return handle;
        }
    }
}
