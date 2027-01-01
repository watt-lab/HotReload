package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;
import lab.watt.hotreload.core.redefine.initfix.InitFixEngine;
import lab.watt.hotreload.core.redefine.initfix.InitFixPlan;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.lang.Module;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 存量实例新字段初始化支持（借鉴 Remold InitFix 的保守纯 Java 实现）。
 *
 * <p>包含三部分能力：</p>
 * <ul>
 *   <li>构造器插桩：在所有 {@code <init>} 的 RETURN 前插入
 *       {@code TrackedInstances.register(this)}，使新建实例可被弱引用跟踪；幂等，已含钩子的类不重复插。</li>
 *   <li>新字段初值提取：对比重定义前反射字段与新字节 ASM 字段，解析新字节 {@code <init>} 中
 *       对新字段的 {@code putfield} 常量表达式（支持常量、基础算术/转换、简单 static final 常量），
 *       无法安全求值的字段保守跳过。</li>
 *   <li>重定义后写回：对仍存活的已跟踪实例，通过 {@link UnsafeAccess} 按字段类型写入新增实例字段初值；
 *       单字段/单实例异常隔离，失败只告警不影响重定义结果。</li>
 * </ul>
 */
public final class InstanceFieldInitSupport {

    private static final String TRACKED_OWNER = "lab/watt/hotreload/core/redefine/TrackedInstances";
    private static final String REGISTER_NAME = "register";
    private static final String REGISTER_DESC = "(Ljava/lang/Object;)V";

    private static final Object UNKNOWN = new Object();
    private static final Object NULL_VALUE = new Object();
    private static final Object THIS = new Object();
    private static final Object UNRESOLVED = new Object();
    private static final Object COERCE_FAILED = new Object();

    private InstanceFieldInitSupport() {
    }

    // ------------------------------------------------------------------
    // 构造器插桩
    // ------------------------------------------------------------------

    /**
     * 创建一个按 watch 根目录匹配、仅对类加载（非重定义）阶段生效的构造器跟踪 transformer。
     * 须在摘要 transformer 之后注册，保证摘要基线仍是原始字节。
     */
    static ClassFileTransformer constructorHookTransformer(List<Path> watchRoots) {
        List<Path> roots = List.copyOf(watchRoots);
        return new ClassFileTransformer() {
            @Override
            public byte[] transform(Module module, ClassLoader loader, String className,
                                    Class<?> classBeingRedefined, ProtectionDomain protectionDomain,
                                    byte[] classfileBuffer) throws IllegalClassFormatException {
                return transformForLoad(roots, loader, className, classBeingRedefined, protectionDomain,
                        classfileBuffer);
            }

            @Override
            public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                                    ProtectionDomain protectionDomain, byte[] classfileBuffer)
                    throws IllegalClassFormatException {
                return transformForLoad(roots, loader, className, classBeingRedefined, protectionDomain,
                        classfileBuffer);
            }
        };
    }

    private static byte[] transformForLoad(List<Path> roots, ClassLoader loader, String className,
                                           Class<?> classBeingRedefined, ProtectionDomain protectionDomain,
                                           byte[] classfileBuffer) {
        try {
            if (classBeingRedefined != null || className == null || loader == null
                    || classfileBuffer == null || !isWatchedLocation(roots, protectionDomain)) {
                return null;
            }
            if (className.endsWith("module-info")) {
                return null;
            }
            return instrumentConstructorsIfNeeded(classfileBuffer);
        } catch (Throwable t) {
            HotReloadLog.debug("[instance-init] transform failed for " + className + ": " + t);
            return null;
        }
    }

    private static boolean isWatchedLocation(List<Path> watchRoots, ProtectionDomain protectionDomain) {
        if (protectionDomain == null) {
            return false;
        }
        CodeSource source = protectionDomain.getCodeSource();
        URL location = source == null ? null : source.getLocation();
        if (location == null || !"file".equalsIgnoreCase(location.getProtocol())) {
            return false;
        }
        try {
            Path path = Paths.get(location.toURI()).toAbsolutePath().normalize();
            boolean directoryUrl = location.getPath().endsWith("/");
            for (Path root : watchRoots) {
                if (path.equals(root) || (directoryUrl && path.startsWith(root))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 非法 URL 或路径忽略
        }
        return false;
    }

    /**
     * 给类的所有 {@code <init>} 在 RETURN 前插入 {@code TrackedInstances.register(this)}。
     * 已含钩子、接口/模块/无构造器类返回原字节（幂等）。
     */
    public static byte[] instrumentConstructors(byte[] classBytes) {
        if (classBytes == null) {
            return null;
        }
        byte[] instrumented = instrumentConstructorsIfNeeded(classBytes);
        return instrumented == null ? classBytes : instrumented;
    }

    /**
     * 需要插桩时返回新字节，否则返回 null。
     */
    static byte[] instrumentConstructorsIfNeeded(byte[] classBytes) {
        if (classBytes == null) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classBytes);
            if ((reader.getAccess() & (Opcodes.ACC_INTERFACE | Opcodes.ACC_MODULE | Opcodes.ACC_ANNOTATION)) != 0) {
                return null;
            }
            HookScan scan = new HookScan();
            reader.accept(scan, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            if (!scan.hasConstructor || scan.alreadyHooked) {
                return null;
            }
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (mv == null || !"<init>".equals(name)) {
                        return mv;
                    }
                    return new MethodVisitor(Opcodes.ASM9, mv) {
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitMethodInsn(Opcodes.INVOKESTATIC, TRACKED_OWNER,
                                        REGISTER_NAME, REGISTER_DESC, false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
            };
            reader.accept(visitor, 0);
            return writer.toByteArray();
        } catch (Throwable t) {
            HotReloadLog.debug("[instance-init] constructor instrumentation failed: " + t);
            return null;
        }
    }

    private static final class HookScan extends ClassVisitor {
        private boolean hasConstructor;
        private boolean alreadyHooked;

        private HookScan() {
            super(Opcodes.ASM9);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor,
                                         String signature, String[] exceptions) {
            if (!"<init>".equals(name)) {
                return null;
            }
            hasConstructor = true;
            return new MethodVisitor(Opcodes.ASM9) {
                @Override
                public void visitMethodInsn(int opcode, String owner, String methodName,
                                            String methodDescriptor, boolean isInterface) {
                    if (opcode == Opcodes.INVOKESTATIC && TRACKED_OWNER.equals(owner)
                            && REGISTER_NAME.equals(methodName) && REGISTER_DESC.equals(methodDescriptor)) {
                        alreadyHooked = true;
                    }
                }
            };
        }
    }

    // ------------------------------------------------------------------
    // 新字段识别与初值提取
    // ------------------------------------------------------------------

    /**
     * 反射采集类的实例字段 key 集合（{@code name:descriptor}），用于重定义前对比新增字段。
     */
    public static Set<String> instanceFieldKeys(Class<?> type) {
        Set<String> keys = new LinkedHashSet<>();
        if (type == null) {
            return keys;
        }
        try {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                keys.add(fieldKey(field.getName(), Type.getDescriptor(field.getType())));
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[instance-init] cannot read declared fields of " + type.getName() + ": " + t);
        }
        return keys;
    }

    /**
     * 便捷入口：以旧类的反射字段为基线，提取新字节相对旧类新增实例字段的常量初值。
     */
    public static Map<String, Object> extractNewFieldInitializers(Class<?> oldClass, byte[] newClassBytes) {
        return extractNewFieldInitializers(newClassBytes, oldClass, instanceFieldKeys(oldClass));
    }

    /**
     * 提取新字节相对 oldFieldKeys 新增的实例字段的常量初值；无法安全求值的字段不出现在结果中。
     */
    public static Map<String, Object> extractNewFieldInitializers(byte[] newClassBytes, Class<?> targetClass,
                                                                 Set<String> oldFieldKeys) {
        if (newClassBytes == null || targetClass == null) {
            return Map.of();
        }
        Set<String> oldKeys = oldFieldKeys == null ? Set.of() : oldFieldKeys;
        try {
            ClassReader reader = new ClassReader(newClassBytes);
            Map<String, NewField> newFields = new LinkedHashMap<>();
            List<ConstructorEvaluator> evaluators = new ArrayList<>();
            String[] internalName = new String[1];
            ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String signature,
                                  String superName, String[] interfaces) {
                    internalName[0] = name;
                }

                @Override
                public FieldVisitor visitField(int access, String name, String descriptor,
                                               String signature, Object value) {
                    if ((access & Opcodes.ACC_STATIC) == 0
                            && !oldKeys.contains(fieldKey(name, descriptor))) {
                        newFields.put(name, new NewField(name, descriptor));
                    }
                    return null;
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    if (!"<init>".equals(name) || internalName[0] == null) {
                        return null;
                    }
                    ConstructorEvaluator evaluator =
                            new ConstructorEvaluator(internalName[0], targetClass, newFields);
                    evaluators.add(evaluator);
                    return evaluator;
                }
            };
            reader.accept(visitor, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

            if (newFields.isEmpty() || evaluators.isEmpty()) {
                return Map.of();
            }
            for (ConstructorEvaluator evaluator : evaluators) {
                if (evaluator.aborted) {
                    HotReloadLog.debug("[instance-init] skip new field initializers for "
                            + targetClass.getName() + ": constructor evaluation aborted");
                    return Map.of();
                }
            }

            Map<String, Object> merged = new LinkedHashMap<>();
            for (ConstructorEvaluator evaluator : evaluators) {
                for (Map.Entry<String, Object> entry : evaluator.assignments.entrySet()) {
                    String fieldName = entry.getKey();
                    Object value = entry.getValue();
                    if (!merged.containsKey(fieldName)) {
                        merged.put(fieldName, value);
                    } else if (!valuesEqual(merged.get(fieldName), value)) {
                        merged.put(fieldName, UNRESOLVED);
                    }
                }
            }

            Map<String, Object> result = new LinkedHashMap<>();
            for (NewField field : newFields.values()) {
                if (!merged.containsKey(field.name)) {
                    continue;
                }
                Object value = merged.get(field.name);
                if (value == UNRESOLVED) {
                    HotReloadLog.debug("[instance-init] skip unresolved initializer for "
                            + targetClass.getName() + "." + field.name);
                    continue;
                }
                result.put(field.name, value);
            }
            return result;
        } catch (Throwable t) {
            HotReloadLog.debug("[instance-init] extraction failed for " + targetClass.getName() + ": " + t);
            return Map.of();
        }
    }

    private static String fieldKey(String name, String descriptor) {
        return name + ":" + descriptor;
    }

    private static final class NewField {
        private final String name;
        private final String descriptor;

        private NewField(String name, String descriptor) {
            this.name = name;
            this.descriptor = descriptor;
        }
    }

    // ------------------------------------------------------------------
    // 构造器常量求值（保守：分支/try-catch/未知表达式一律跳过）
    // ------------------------------------------------------------------

    private static final class ConstructorEvaluator extends MethodVisitor {
        private final String targetInternalName;
        private final Class<?> targetClass;
        private final Map<String, NewField> newFields;
        private final List<Object> stack = new ArrayList<>();
        private final Map<Integer, Object> locals = new LinkedHashMap<>();
        private final Map<String, Object> assignments = new LinkedHashMap<>();
        private boolean aborted;

        private ConstructorEvaluator(String targetInternalName, Class<?> targetClass,
                                     Map<String, NewField> newFields) {
            super(Opcodes.ASM9);
            this.targetInternalName = targetInternalName;
            this.targetClass = targetClass;
            this.newFields = newFields;
            this.locals.put(0, THIS);
        }

        private void abort() {
            aborted = true;
        }

        private boolean stopped() {
            return aborted;
        }

        private void push(Object value) {
            stack.add(value == null ? NULL_VALUE : value);
        }

        private Object pop() {
            if (stack.isEmpty()) {
                return UNKNOWN;
            }
            return stack.remove(stack.size() - 1);
        }

        private Object peek() {
            if (stack.isEmpty()) {
                return UNKNOWN;
            }
            return stack.get(stack.size() - 1);
        }

        @Override
        public void visitTryCatchBlock(org.objectweb.asm.Label start, org.objectweb.asm.Label end,
                                       org.objectweb.asm.Label handler, String type) {
            abort();
        }

        @Override
        public void visitJumpInsn(int opcode, org.objectweb.asm.Label label) {
            abort();
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, org.objectweb.asm.Label dflt,
                                         org.objectweb.asm.Label... labels) {
            abort();
        }

        @Override
        public void visitLookupSwitchInsn(org.objectweb.asm.Label dflt, int[] keys,
                                          org.objectweb.asm.Label[] labels) {
            abort();
        }

        @Override
        public void visitVarInsn(int opcode, int var) {
            if (stopped()) {
                return;
            }
            switch (opcode) {
                case Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD, Opcodes.DLOAD, Opcodes.ALOAD ->
                        push(locals.getOrDefault(var, UNKNOWN));
                case Opcodes.ISTORE, Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE, Opcodes.ASTORE ->
                        locals.put(var, pop());
                case Opcodes.RET -> abort();
                default -> abort();
            }
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            if (stopped()) {
                return;
            }
            switch (opcode) {
                case Opcodes.BIPUSH, Opcodes.SIPUSH -> push(operand);
                case Opcodes.NEWARRAY -> {
                    pop();
                    push(UNKNOWN);
                }
                default -> abort();
            }
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            if (stopped()) {
                return;
            }
            switch (opcode) {
                case Opcodes.NEW -> push(UNKNOWN);
                case Opcodes.ANEWARRAY -> {
                    pop();
                    push(UNKNOWN);
                }
                case Opcodes.CHECKCAST -> {
                    // 保持栈顶值
                }
                case Opcodes.INSTANCEOF -> {
                    pop();
                    push(UNKNOWN);
                }
                default -> abort();
            }
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            if (stopped()) {
                return;
            }
            switch (opcode) {
                case Opcodes.GETSTATIC -> push(resolveStaticConstant(owner, name, targetClass));
                case Opcodes.PUTSTATIC -> pop();
                case Opcodes.GETFIELD -> {
                    Object receiver = pop();
                    if (receiver == THIS && owner.equals(targetInternalName)
                            && assignments.containsKey(name)) {
                        Object assigned = assignments.get(name);
                        if (assigned == UNRESOLVED) {
                            push(UNKNOWN);
                        } else {
                            push(assigned == null ? NULL_VALUE : assigned);
                        }
                    } else {
                        push(UNKNOWN);
                    }
                }
                case Opcodes.PUTFIELD -> {
                    Object rawValue = pop();
                    Object receiver = pop();
                    if (receiver == THIS && owner.equals(targetInternalName)) {
                        NewField newField = newFields.get(name);
                        if (newField != null && newField.descriptor.equals(descriptor)) {
                            assignments.put(name, evaluateFieldValue(rawValue, descriptor));
                        }
                    }
                }
                default -> abort();
            }
        }

        private Object evaluateFieldValue(Object rawValue, String descriptor) {
            if (rawValue == UNKNOWN || rawValue == THIS || rawValue == UNRESOLVED) {
                return UNRESOLVED;
            }
            Object coerced = coerceByDescriptor(rawValue, descriptor, targetClass);
            return coerced == COERCE_FAILED ? UNRESOLVED : coerced;
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                    boolean isInterface) {
            if (stopped()) {
                return;
            }
            Type[] argumentTypes = Type.getArgumentTypes(descriptor);
            Type returnType = Type.getReturnType(descriptor);
            for (int i = 0; i < argumentTypes.length; i++) {
                pop();
            }
            if (opcode != Opcodes.INVOKESTATIC) {
                pop();
            }
            if (returnType.getSort() != Type.VOID) {
                push(UNKNOWN);
            }
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle,
                                           Object... bootstrapMethodArguments) {
            if (stopped()) {
                return;
            }
            Type[] argumentTypes = Type.getArgumentTypes(descriptor);
            Type returnType = Type.getReturnType(descriptor);
            for (int i = 0; i < argumentTypes.length; i++) {
                pop();
            }
            if (returnType.getSort() != Type.VOID) {
                push(UNKNOWN);
            }
        }

        @Override
        public void visitLdcInsn(Object value) {
            if (stopped()) {
                return;
            }
            if (value instanceof Type || value instanceof Handle || value instanceof ConstantDynamic) {
                push(UNKNOWN);
            } else {
                push(value == null ? NULL_VALUE : value);
            }
        }

        @Override
        public void visitIincInsn(int var, int increment) {
            if (stopped()) {
                return;
            }
            Object current = locals.getOrDefault(var, UNKNOWN);
            Integer intValue = asInt(current);
            locals.put(var, intValue == null ? UNKNOWN : intValue + increment);
        }

        @Override
        public void visitInsn(int opcode) {
            if (stopped()) {
                return;
            }
            handleInsn(opcode);
        }

        private void handleInsn(int opcode) {
            switch (opcode) {
                case Opcodes.NOP -> {
                }
                case Opcodes.ACONST_NULL -> push(NULL_VALUE);
                case Opcodes.ICONST_M1 -> push(-1);
                case Opcodes.ICONST_0 -> push(0);
                case Opcodes.ICONST_1 -> push(1);
                case Opcodes.ICONST_2 -> push(2);
                case Opcodes.ICONST_3 -> push(3);
                case Opcodes.ICONST_4 -> push(4);
                case Opcodes.ICONST_5 -> push(5);
                case Opcodes.LCONST_0 -> push(0L);
                case Opcodes.LCONST_1 -> push(1L);
                case Opcodes.FCONST_0 -> push(0f);
                case Opcodes.FCONST_1 -> push(1f);
                case Opcodes.FCONST_2 -> push(2f);
                case Opcodes.DCONST_0 -> push(0d);
                case Opcodes.DCONST_1 -> push(1d);

                case Opcodes.POP, Opcodes.POP2 -> pop();
                case Opcodes.DUP -> push(peek());
                case Opcodes.DUP_X1 -> {
                    Object v1 = pop();
                    Object v2 = pop();
                    push(v1);
                    push(v2);
                    push(v1);
                }
                case Opcodes.DUP_X2 -> {
                    Object v1 = pop();
                    Object v2 = pop();
                    Object v3 = pop();
                    push(v1);
                    push(v3);
                    push(v2);
                    push(v1);
                }
                case Opcodes.DUP2 -> {
                    Object v1 = pop();
                    if (isWide(v1)) {
                        push(v1);
                        push(v1);
                    } else {
                        Object v2 = pop();
                        push(v2);
                        push(v1);
                        push(v2);
                        push(v1);
                    }
                }
                case Opcodes.DUP2_X1 -> {
                    Object v1 = pop();
                    if (isWide(v1)) {
                        Object v2 = pop();
                        push(v1);
                        push(v2);
                        push(v1);
                    } else {
                        Object v2 = pop();
                        Object v3 = pop();
                        push(v2);
                        push(v1);
                        push(v3);
                        push(v2);
                        push(v1);
                    }
                }
                case Opcodes.DUP2_X2 -> {
                    Object v1 = pop();
                    if (isWide(v1)) {
                        Object v2 = pop();
                        if (isWide(v2)) {
                            push(v1);
                            push(v2);
                            push(v1);
                        } else {
                            Object v3 = pop();
                            push(v1);
                            push(v3);
                            push(v2);
                            push(v1);
                        }
                    } else {
                        Object v2 = pop();
                        Object v3 = pop();
                        if (isWide(v3)) {
                            push(v2);
                            push(v1);
                            push(v3);
                            push(v2);
                            push(v1);
                        } else {
                            Object v4 = pop();
                            push(v2);
                            push(v1);
                            push(v4);
                            push(v3);
                            push(v2);
                            push(v1);
                        }
                    }
                }
                case Opcodes.SWAP -> {
                    Object v1 = pop();
                    Object v2 = pop();
                    push(v1);
                    push(v2);
                }

                case Opcodes.IADD -> intBinary((a, b) -> a + b);
                case Opcodes.ISUB -> intBinary((a, b) -> a - b);
                case Opcodes.IMUL -> intBinary((a, b) -> a * b);
                case Opcodes.IDIV -> intBinary((a, b) -> b == 0 ? null : a / b);
                case Opcodes.IREM -> intBinary((a, b) -> b == 0 ? null : a % b);
                case Opcodes.ISHL -> intBinary((a, b) -> a << (b & 0x1f));
                case Opcodes.ISHR -> intBinary((a, b) -> a >> (b & 0x1f));
                case Opcodes.IUSHR -> intBinary((a, b) -> a >>> (b & 0x1f));
                case Opcodes.IAND -> intBinary((a, b) -> a & b);
                case Opcodes.IOR -> intBinary((a, b) -> a | b);
                case Opcodes.IXOR -> intBinary((a, b) -> a ^ b);
                case Opcodes.INEG -> {
                    Integer a = asInt(pop());
                    push(a == null ? UNKNOWN : -a);
                }

                case Opcodes.LADD -> longBinary((a, b) -> a + b);
                case Opcodes.LSUB -> longBinary((a, b) -> a - b);
                case Opcodes.LMUL -> longBinary((a, b) -> a * b);
                case Opcodes.LDIV -> longBinary((a, b) -> b == 0 ? null : a / b);
                case Opcodes.LREM -> longBinary((a, b) -> b == 0 ? null : a % b);
                case Opcodes.LSHL -> longShift((a, b) -> a << (b & 0x3f));
                case Opcodes.LSHR -> longShift((a, b) -> a >> (b & 0x3f));
                case Opcodes.LUSHR -> longShift((a, b) -> a >>> (b & 0x3f));
                case Opcodes.LAND -> longBinary((a, b) -> a & b);
                case Opcodes.LOR -> longBinary((a, b) -> a | b);
                case Opcodes.LXOR -> longBinary((a, b) -> a ^ b);
                case Opcodes.LNEG -> {
                    Long a = asLong(pop());
                    push(a == null ? UNKNOWN : -a);
                }

                case Opcodes.FADD -> floatBinary((a, b) -> a + b);
                case Opcodes.FSUB -> floatBinary((a, b) -> a - b);
                case Opcodes.FMUL -> floatBinary((a, b) -> a * b);
                case Opcodes.FDIV -> floatBinary((a, b) -> a / b);
                case Opcodes.FREM -> floatBinary((a, b) -> a % b);
                case Opcodes.FNEG -> {
                    Float a = asFloat(pop());
                    push(a == null ? UNKNOWN : -a);
                }

                case Opcodes.DADD -> doubleBinary((a, b) -> a + b);
                case Opcodes.DSUB -> doubleBinary((a, b) -> a - b);
                case Opcodes.DMUL -> doubleBinary((a, b) -> a * b);
                case Opcodes.DDIV -> doubleBinary((a, b) -> a / b);
                case Opcodes.DREM -> doubleBinary((a, b) -> a % b);
                case Opcodes.DNEG -> {
                    Double a = asDouble(pop());
                    push(a == null ? UNKNOWN : -a);
                }

                case Opcodes.I2L -> {
                    Long v = toLong(pop());
                    push(v == null ? UNKNOWN : v);
                }
                case Opcodes.I2F -> {
                    Float v = toFloat(pop());
                    push(v == null ? UNKNOWN : v);
                }
                case Opcodes.I2D -> {
                    Double v = toDouble(pop());
                    push(v == null ? UNKNOWN : v);
                }
                case Opcodes.L2I -> {
                    Integer v = toInt(pop());
                    push(v == null ? UNKNOWN : v);
                }
                case Opcodes.L2F -> {
                    Float v = toFloat(pop());
                    push(v == null ? UNKNOWN : v);
                }
                case Opcodes.L2D -> {
                    Double v = toDouble(pop());
                    push(v == null ? UNKNOWN : v);
                }
                case Opcodes.F2I -> {
                    Integer v = toInt(pop());
                    push(v == null ? UNKNOWN : v);
                }
                case Opcodes.F2L -> {
                    Long v = toLong(pop());
                    push(v == null ? UNKNOWN : v);
                }
                case Opcodes.F2D -> {
                    Double v = toDouble(pop());
                    push(v == null ? UNKNOWN : v);
                }
                case Opcodes.D2I -> {
                    Integer v = toInt(pop());
                    push(v == null ? UNKNOWN : v);
                }
                case Opcodes.D2L -> {
                    Long v = toLong(pop());
                    push(v == null ? UNKNOWN : v);
                }
                case Opcodes.D2F -> {
                    Float v = toFloat(pop());
                    push(v == null ? UNKNOWN : v);
                }
                case Opcodes.I2B -> {
                    Integer a = asInt(pop());
                    push(a == null ? UNKNOWN : (int) (byte) a.intValue());
                }
                case Opcodes.I2C -> {
                    Integer a = asInt(pop());
                    push(a == null ? UNKNOWN : (int) (char) a.intValue());
                }
                case Opcodes.I2S -> {
                    Integer a = asInt(pop());
                    push(a == null ? UNKNOWN : (int) (short) a.intValue());
                }

                case Opcodes.IALOAD, Opcodes.LALOAD, Opcodes.FALOAD, Opcodes.DALOAD, Opcodes.AALOAD,
                        Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD -> {
                    pop();
                    pop();
                    push(UNKNOWN);
                }
                case Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE, Opcodes.DASTORE, Opcodes.AASTORE,
                        Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE -> {
                    pop();
                    pop();
                    pop();
                }
                case Opcodes.ARRAYLENGTH -> {
                    pop();
                    push(UNKNOWN);
                }
                case Opcodes.MONITORENTER, Opcodes.MONITOREXIT -> pop();
                case Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN,
                        Opcodes.ARETURN, Opcodes.RETURN -> {
                }
                case Opcodes.ATHROW -> abort();
                default -> abort();
            }
        }

        private boolean isWide(Object value) {
            return value instanceof Long || value instanceof Double;
        }

        private void intBinary(IntOperation operation) {
            Integer b = asInt(pop());
            Integer a = asInt(pop());
            if (a == null || b == null) {
                push(UNKNOWN);
                return;
            }
            Integer result = operation.apply(a, b);
            push(result == null ? UNKNOWN : result);
        }

        private void longBinary(LongOperation operation) {
            Long b = asLong(pop());
            Long a = asLong(pop());
            if (a == null || b == null) {
                push(UNKNOWN);
                return;
            }
            Long result = operation.apply(a, b);
            push(result == null ? UNKNOWN : result);
        }

        private void longShift(LongShiftOperation operation) {
            Integer b = asInt(pop());
            Long a = asLong(pop());
            if (a == null || b == null) {
                push(UNKNOWN);
                return;
            }
            push(operation.apply(a, b));
        }

        private void floatBinary(FloatOperation operation) {
            Float b = asFloat(pop());
            Float a = asFloat(pop());
            if (a == null || b == null) {
                push(UNKNOWN);
                return;
            }
            push(operation.apply(a, b));
        }

        private void doubleBinary(DoubleOperation operation) {
            Double b = asDouble(pop());
            Double a = asDouble(pop());
            if (a == null || b == null) {
                push(UNKNOWN);
                return;
            }
            push(operation.apply(a, b));
        }
    }

    private interface IntOperation {
        Integer apply(int a, int b);
    }

    private interface LongOperation {
        Long apply(long a, long b);
    }

    private interface LongShiftOperation {
        Long apply(long a, int b);
    }

    private interface FloatOperation {
        float apply(float a, float b);
    }

    private interface DoubleOperation {
        double apply(double a, double b);
    }

    private static Integer asInt(Object value) {
        if (value == UNKNOWN || value == THIS || value == NULL_VALUE || value == UNRESOLVED) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof Character ch) {
            return (int) ch.charValue();
        }
        if (value instanceof Boolean bool) {
            return bool ? 1 : 0;
        }
        return null;
    }

    private static Long asLong(Object value) {
        if (value == UNKNOWN || value == THIS || value == NULL_VALUE || value == UNRESOLVED) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof Character ch) {
            return (long) ch.charValue();
        }
        if (value instanceof Boolean bool) {
            return bool ? 1L : 0L;
        }
        return null;
    }

    private static Float asFloat(Object value) {
        if (value == UNKNOWN || value == THIS || value == NULL_VALUE || value == UNRESOLVED) {
            return null;
        }
        if (value instanceof Number number) {
            return number.floatValue();
        }
        if (value instanceof Character ch) {
            return (float) ch.charValue();
        }
        if (value instanceof Boolean bool) {
            return bool ? 1f : 0f;
        }
        return null;
    }

    private static Double asDouble(Object value) {
        if (value == UNKNOWN || value == THIS || value == NULL_VALUE || value == UNRESOLVED) {
            return null;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof Character ch) {
            return (double) ch.charValue();
        }
        if (value instanceof Boolean bool) {
            return bool ? 1d : 0d;
        }
        return null;
    }

    private static Integer toInt(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof Character ch) {
            return (int) ch.charValue();
        }
        if (value instanceof Boolean bool) {
            return bool ? 1 : 0;
        }
        return null;
    }

    private static Long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof Character ch) {
            return (long) ch.charValue();
        }
        if (value instanceof Boolean bool) {
            return bool ? 1L : 0L;
        }
        return null;
    }

    private static Float toFloat(Object value) {
        if (value instanceof Number number) {
            return number.floatValue();
        }
        if (value instanceof Character ch) {
            return (float) ch.charValue();
        }
        if (value instanceof Boolean bool) {
            return bool ? 1f : 0f;
        }
        return null;
    }

    private static Double toDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof Character ch) {
            return (double) ch.charValue();
        }
        if (value instanceof Boolean bool) {
            return bool ? 1d : 0d;
        }
        return null;
    }

    private static Object resolveStaticConstant(String owner, String name, Class<?> targetClass) {
        try {
            ClassLoader loader = targetClass != null ? targetClass.getClassLoader() : null;
            Class<?> ownerClass = BytecodeValueEvaluator.classForInternalName(owner, loader);
            if (ownerClass == null) {
                return UNKNOWN;
            }
            Field field = null;
            for (Class<?> type = ownerClass; type != null; type = type.getSuperclass()) {
                try {
                    field = type.getDeclaredField(name);
                    break;
                } catch (NoSuchFieldException ignored) {
                    // 继续向父类查找
                }
            }
            if (field == null || !Modifier.isStatic(field.getModifiers())
                    || !Modifier.isFinal(field.getModifiers())) {
                return UNKNOWN;
            }
            try {
                field.setAccessible(true);
            } catch (Throwable ignored) {
                // public 字段可能无需 setAccessible
            }
            Object value = field.get(null);
            return value == null ? NULL_VALUE : value;
        } catch (Throwable t) {
            return UNKNOWN;
        }
    }

    private static boolean valuesEqual(Object a, Object b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null || a == UNRESOLVED || b == UNRESOLVED) {
            return false;
        }
        return Objects.equals(a, b);
    }

    // ------------------------------------------------------------------
    // 值转换
    // ------------------------------------------------------------------

    private static Object coerceByDescriptor(Object rawValue, String descriptor, Class<?> targetClass) {
        Object raw = rawValue;
        if (raw == UNKNOWN || raw == THIS || raw == UNRESOLVED) {
            return COERCE_FAILED;
        }
        if (raw == NULL_VALUE) {
            raw = null;
        }
        if (raw == null) {
            return descriptor.length() > 1 ? null : COERCE_FAILED;
        }
        switch (descriptor) {
            case "Z":
                if (raw instanceof Boolean bool) {
                    return bool;
                }
                if (raw instanceof Character ch) {
                    return ch.charValue() != 0;
                }
                if (raw instanceof Number number) {
                    return number.intValue() != 0;
                }
                return COERCE_FAILED;
            case "C":
                if (raw instanceof Character ch) {
                    return ch;
                }
                if (raw instanceof Number number) {
                    return (char) number.intValue();
                }
                return COERCE_FAILED;
            case "B":
                if (raw instanceof Number number) {
                    return number.byteValue();
                }
                if (raw instanceof Character ch) {
                    return (byte) ch.charValue();
                }
                return COERCE_FAILED;
            case "S":
                if (raw instanceof Number number) {
                    return number.shortValue();
                }
                if (raw instanceof Character ch) {
                    return (short) ch.charValue();
                }
                return COERCE_FAILED;
            case "I":
                if (raw instanceof Number number) {
                    return number.intValue();
                }
                if (raw instanceof Character ch) {
                    return (int) ch.charValue();
                }
                if (raw instanceof Boolean bool) {
                    return bool ? 1 : 0;
                }
                return COERCE_FAILED;
            case "J":
                if (raw instanceof Number number) {
                    return number.longValue();
                }
                if (raw instanceof Character ch) {
                    return (long) ch.charValue();
                }
                if (raw instanceof Boolean bool) {
                    return bool ? 1L : 0L;
                }
                return COERCE_FAILED;
            case "F":
                if (raw instanceof Number number) {
                    return number.floatValue();
                }
                if (raw instanceof Character ch) {
                    return (float) ch.charValue();
                }
                return COERCE_FAILED;
            case "D":
                if (raw instanceof Number number) {
                    return number.doubleValue();
                }
                if (raw instanceof Character ch) {
                    return (double) ch.charValue();
                }
                if (raw instanceof Boolean bool) {
                    return bool ? 1d : 0d;
                }
                return COERCE_FAILED;
            default:
                break;
        }
        if (descriptor.startsWith("L") && descriptor.endsWith(";")) {
            String internalName = descriptor.substring(1, descriptor.length() - 1);
            ClassLoader loader = targetClass != null ? targetClass.getClassLoader() : null;
            Class<?> expected = BytecodeValueEvaluator.classForInternalName(internalName, loader);
            if (expected != null) {
                return expected.isInstance(raw) ? raw : COERCE_FAILED;
            }
            return COERCE_FAILED;
        }
        return COERCE_FAILED;
    }

    // ------------------------------------------------------------------
    // 重定义后写回存量实例
    // ------------------------------------------------------------------

    /**
     * 重定义成功后调用：提取新增实例字段常量初值，并写入所有仍存活的已跟踪实例。
     * 每个字段/实例异常隔离，失败只告警。
     *
     * <p>优先走 InitFix v2（条件写 + 切片回放 + 台账）；计划为空或分析失败时回退旧常量写路径，
     * 保持既有行为兼容。</p>
     */
    public static void applyNewFieldInitializers(Class<?> targetClass, byte[] newClassBytes,
                                                 Set<String> oldFieldKeys) {
        if (targetClass == null || newClassBytes == null) {
            return;
        }
        List<Object> instances = TrackedInstances.snapshotFor(targetClass);
        if (instances.isEmpty()) {
            return;
        }
        try {
            InitFixPlan initFixPlan = InitFixEngine.analyze(targetClass.getName(), targetClass,
                    oldFieldKeys, newClassBytes, targetClass.getClassLoader());
            if (InitFixEngine.hasInstanceFieldWork(initFixPlan)) {
                InitFixEngine.apply(initFixPlan, targetClass);
                return;
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[instance-init] InitFix v2 apply failed for "
                    + targetClass.getName() + ", fallback to legacy path: " + t);
        }
        legacyApplyNewFieldInitializers(targetClass, newClassBytes, oldFieldKeys, instances);
    }

    /** 旧路径：提取常量初值并写回已跟踪实例（保持既有测试行为）。 */
    private static void legacyApplyNewFieldInitializers(Class<?> targetClass, byte[] newClassBytes,
                                                        Set<String> oldFieldKeys, List<Object> instances) {
        Map<String, Object> initializers =
                extractNewFieldInitializers(newClassBytes, targetClass, oldFieldKeys);
        if (initializers.isEmpty()) {
            return;
        }
        Map<Field, Object> fields = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : initializers.entrySet()) {
            String fieldName = entry.getKey();
            try {
                Field field = targetClass.getDeclaredField(fieldName);
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                } catch (Throwable ignored) {
                    // final 字段由 Unsafe 写入
                }
                fields.put(field, entry.getValue());
            } catch (NoSuchFieldException e) {
                // 单测 FakeInstrumentation 不会真正重定义，新字段反射不可见是预期情况
                HotReloadLog.debug("[instance-init] new field not visible after redefinition: "
                        + targetClass.getName() + "." + fieldName);
            } catch (Throwable t) {
                HotReloadLog.warn("[instance-init] cannot resolve new field "
                        + targetClass.getName() + "." + fieldName + ": " + t);
            }
        }
        if (fields.isEmpty()) {
            return;
        }
        int updatedInstances = 0;
        int writes = 0;
        int failures = 0;
        for (Object instance : instances) {
            if (instance == null) {
                continue;
            }
            int instanceWrites = 0;
            for (Map.Entry<Field, Object> entry : fields.entrySet()) {
                Field field = entry.getKey();
                try {
                    if (writeInstanceField(instance, field, entry.getValue())) {
                        instanceWrites++;
                        writes++;
                    } else {
                        failures++;
                    }
                } catch (Throwable t) {
                    failures++;
                    HotReloadLog.warn("[instance-init] cannot initialize " + targetClass.getName()
                            + "." + field.getName() + ": " + t);
                }
            }
            if (instanceWrites > 0) {
                updatedInstances++;
            }
        }
        if (writes > 0) {
            HotReloadLog.info("[instance-init] initialized " + updatedInstances
                    + " tracked instance(s) of " + targetClass.getName()
                    + " with " + fields.size() + " new field(s) " + fieldNames(fields)
                    + (failures > 0 ? " (failures=" + failures + ")" : ""));
        } else if (failures > 0) {
            HotReloadLog.warn("[instance-init] failed to initialize new field(s) " + fieldNames(fields)
                    + " on " + instances.size() + " tracked instance(s) of " + targetClass.getName());
        }
    }

    /**
     * 供 InitFix v2 运行时驱动使用的 Unsafe 实例字段写入（公开供 initfix 包调用）。
     * Unsafe 不可用返回 false，由驱动回退反射。
     */
    public static boolean tryUnsafeWriteInstance(Object target, Field field, Object value) {
        if (target == null || field == null) {
            return false;
        }
        Object coerced = coerceByDescriptor(value == null ? NULL_VALUE : value,
                Type.getDescriptor(field.getType()),
                field.getDeclaringClass() == null ? null : field.getDeclaringClass());
        if (coerced == COERCE_FAILED) {
            return false;
        }
        return UnsafeAccess.putInstance(target, field, coerced);
    }

    private static String fieldNames(Map<Field, Object> fields) {
        List<String> names = new ArrayList<>(fields.size());
        for (Field field : fields.keySet()) {
            names.add(field.getName());
        }
        return names.toString();
    }

    private static boolean writeInstanceField(Object instance, Field field, Object value) {
        Object coerced = coerceByDescriptor(value == null ? NULL_VALUE : value,
                Type.getDescriptor(field.getType()),
                field.getDeclaringClass() == null ? null : field.getDeclaringClass());
        if (coerced == COERCE_FAILED) {
            HotReloadLog.warn("[instance-init] incompatible initial value for "
                    + field.getDeclaringClass().getName() + "." + field.getName()
                    + " (" + field.getType().getName() + "): " + value);
            return false;
        }
        if (UnsafeAccess.putInstance(instance, field, coerced)) {
            return true;
        }
        try {
            field.setAccessible(true);
            field.set(instance, coerced);
            return true;
        } catch (Throwable t) {
            HotReloadLog.warn("[instance-init] cannot write " + field.getDeclaringClass().getName()
                    + "." + field.getName() + " on instance of " + instance.getClass().getName() + ": " + t);
            return false;
        }
    }
}
