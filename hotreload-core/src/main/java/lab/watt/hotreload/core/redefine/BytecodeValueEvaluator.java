package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 受限的字节码栈式求值器（包内私有），供静态字段刷新与枚举常量解析复用。
 *
 * <p>只解释 {@code <clinit>} 中的白名单操作码：常量、算术/类型转换、数组创建与存取、
 * 字段读写、{@code new}/{@code invokespecial <init>}/{@code invokestatic}/{@code invokevirtual}/
 * {@code invokeinterface} 与 {@code invokedynamic} 字符串拼接。方法调用与对象创建采用延迟求值，
 * 只有结果真正流入 {@code putstatic} 等消费点时才会反射执行；无返回值的语句调用不会被执行，
 * 避免重复触发静态块副作用。</p>
 *
 * <p>遇到分支/跳转/异常处理/未知操作码、反射调用失败或超过步数上限时，放弃无法安全求值的表达式，
 * 返回 {@link #UNRESOLVED} 标记并记录调试日志，不影响其它字段。</p>
 */
final class BytecodeValueEvaluator {

    /** 无法安全求值的表达式结果标记（区别于合法的 null 值）。 */
    static final Object UNRESOLVED = new Object();

    private static final Object UNKNOWN = new Object();
    private static final Object NULL = new Object();
    private static final Object NOT_CREATED = new Object();
    private static final int MAX_STEPS = 20000;
    private static final int MAX_ARRAY_SIZE = 4096;

    private BytecodeValueEvaluator() {
    }

    /**
     * 一次 {@code <clinit>} 求值结果。
     */
    static final class EvaluationResult {
        /** 字段名 -> 求值结果；{@link #UNRESOLVED} 表示该字段初始化表达式无法求值。 */
        final Map<String, Object> staticFieldValues = new LinkedHashMap<>();
        /** {@code <clinit>} 中记录到的构造器调用（枚举常量解析依赖）。 */
        final List<ConstructorInvocation> constructorInvocations = new ArrayList<>();
        /** 是否因分支/未知指令/步数超限而中止（中止后的指令未求值）。 */
        boolean aborted;

        boolean hasStaticField(String fieldName) {
            return staticFieldValues.containsKey(fieldName);
        }

        Object staticFieldValue(String fieldName) {
            return staticFieldValues.get(fieldName);
        }
    }

    /**
     * {@code <clinit>} 中的一次构造器调用。
     */
    static final class ConstructorInvocation {
        final String ownerInternalName;
        final String descriptor;
        /** 与构造器 descriptor 参数一一对应的实参（{@link #UNRESOLVED} 表示该参数不可求值）。 */
        final Object[] arguments;
        /** 构造出的实例；未执行或失败时为 {@link #UNRESOLVED}。 */
        Object instance = UNRESOLVED;

        ConstructorInvocation(String ownerInternalName, String descriptor, int argCount) {
            this.ownerInternalName = ownerInternalName;
            this.descriptor = descriptor;
            this.arguments = new Object[argCount];
            Arrays.fill(this.arguments, UNRESOLVED);
        }
    }

    /**
     * 解析并求值 {@code <clinit>}。
     */
    static EvaluationResult evaluate(byte[] classBytes, Class<?> targetClass) {
        EvaluationResult result = new EvaluationResult();
        if (classBytes == null || targetClass == null) {
            result.aborted = true;
            return result;
        }
        Interpreter interpreter = new Interpreter(targetClass, result);
        try {
            ClassReader reader = new ClassReader(classBytes);
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                private boolean foundClinit;

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    if (!"<clinit>".equals(name)) {
                        return null;
                    }
                    foundClinit = true;
                    return interpreter.newClinitVisitor();
                }

                @Override
                public void visitEnd() {
                    // 没有 <clinit> 时结果为空，属于正常情况
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (Throwable t) {
            result.aborted = true;
            HotReloadLog.debug("[bytecode] evaluate failed for " + targetClass.getName() + ": " + t);
        }
        return result;
    }

    // ------------------------------------------------------------------
    // 供枚举解析复用的 Class 加载辅助
    // ------------------------------------------------------------------

    static Class<?> classForInternalName(String internalName, ClassLoader loader) {
        if (internalName == null || internalName.isEmpty()) {
            return null;
        }
        String dotted = internalName.replace('/', '.');
        try {
            ClassLoader effective = loader != null ? loader : BytecodeValueEvaluator.class.getClassLoader();
            if (effective == null) {
                return Class.forName(dotted, false, null);
            }
            return Class.forName(dotted, false, effective);
        } catch (Throwable t) {
            return null;
        }
    }

    static Class<?> classForType(Type type, ClassLoader loader) {
        if (type == null) {
            return null;
        }
        switch (type.getSort()) {
            case Type.VOID:
                return void.class;
            case Type.BOOLEAN:
                return boolean.class;
            case Type.CHAR:
                return char.class;
            case Type.BYTE:
                return byte.class;
            case Type.SHORT:
                return short.class;
            case Type.INT:
                return int.class;
            case Type.FLOAT:
                return float.class;
            case Type.LONG:
                return long.class;
            case Type.DOUBLE:
                return double.class;
            case Type.ARRAY:
                return classForInternalName(type.getDescriptor(), loader);
            case Type.OBJECT:
                return classForInternalName(type.getInternalName(), loader);
            default:
                return null;
        }
    }

    // ------------------------------------------------------------------
    // 值包装
    // ------------------------------------------------------------------

    private static final class Deferred {
        private final Supplier<Object> evaluator;
        private boolean forced;
        private Object value = UNKNOWN;

        Deferred(Supplier<Object> evaluator) {
            this.evaluator = evaluator;
        }

        Object force() {
            if (!forced) {
                forced = true;
                try {
                    Object v = evaluator.get();
                    value = v == null ? NULL : v;
                } catch (Throwable t) {
                    HotReloadLog.debug("[bytecode] deferred evaluation failed: " + cause(t));
                    value = UNKNOWN;
                }
            }
            return value;
        }
    }

    private static final class PendingNew {
        final String ownerInternalName;
        Deferred creation;
        Object instance = NOT_CREATED;

        PendingNew(String ownerInternalName) {
            this.ownerInternalName = ownerInternalName;
        }
    }

    // ------------------------------------------------------------------
    // <clinit> 解释器
    // ------------------------------------------------------------------

    private static final class Interpreter {

        private final Class<?> targetClass;
        private final ClassLoader loader;
        private final String targetInternalName;
        private final EvaluationResult result;
        private final List<Object> stack = new ArrayList<>();
        private final Map<Integer, Object> locals = new HashMap<>();
        private boolean aborted;
        private int steps;

        Interpreter(Class<?> targetClass, EvaluationResult result) {
            this.targetClass = targetClass;
            this.loader = targetClass.getClassLoader();
            this.targetInternalName = targetClass.getName().replace('.', '/');
            this.result = result;
        }

        MethodVisitor newClinitVisitor() {
            return new MethodVisitor(Opcodes.ASM9) {

                @Override
                public void visitTryCatchBlock(org.objectweb.asm.Label start, org.objectweb.asm.Label end,
                                               org.objectweb.asm.Label handler, String type) {
                    // 异常处理流程无法安全模拟，放弃后续求值
                    abort("try-catch block");
                }

                @Override
                public void visitInsn(int opcode) {
                    if (!beginStep()) {
                        return;
                    }
                    handleInsn(opcode);
                }

                @Override
                public void visitIntInsn(int opcode, int operand) {
                    if (!beginStep()) {
                        return;
                    }
                    if (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) {
                        push(operand);
                    } else if (opcode == Opcodes.NEWARRAY) {
                        Object countValue = resolveOrNull(pop());
                        Integer count = asInt(countValue);
                        if (count == null || countValue == UNKNOWN || count < 0 || count > MAX_ARRAY_SIZE) {
                            push(UNKNOWN);
                        } else {
                            push(Array.newInstance(primitiveArrayType(operand), count));
                        }
                    } else {
                        abort("unsupported int instruction " + opcode);
                    }
                }

                @Override
                public void visitVarInsn(int opcode, int var) {
                    if (!beginStep()) {
                        return;
                    }
                    switch (opcode) {
                        case Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD, Opcodes.DLOAD, Opcodes.ALOAD ->
                                push(locals.getOrDefault(var, UNKNOWN));
                        case Opcodes.ISTORE, Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE, Opcodes.ASTORE ->
                                locals.put(var, pop());
                        case Opcodes.RET -> abort("ret instruction");
                        default -> abort("unsupported var instruction " + opcode);
                    }
                }

                @Override
                public void visitTypeInsn(int opcode, String type) {
                    if (!beginStep()) {
                        return;
                    }
                    switch (opcode) {
                        case Opcodes.NEW -> push(new PendingNew(type));
                        case Opcodes.ANEWARRAY -> handleANewArray(type);
                        case Opcodes.CHECKCAST -> {
                            // 保持栈顶值，后续使用点再做类型匹配
                        }
                        case Opcodes.INSTANCEOF -> handleInstanceOf(type);
                        default -> abort("unsupported type instruction " + opcode);
                    }
                }

                @Override
                public void visitFieldInsn(int opcode, String owner, String fieldName, String descriptor) {
                    if (!beginStep()) {
                        return;
                    }
                    switch (opcode) {
                        case Opcodes.GETSTATIC -> handleGetStatic(owner, fieldName);
                        case Opcodes.PUTSTATIC -> handlePutStatic(owner, fieldName);
                        case Opcodes.GETFIELD -> handleGetField(fieldName);
                        case Opcodes.PUTFIELD -> handlePutField(fieldName);
                        default -> abort("unsupported field instruction " + opcode);
                    }
                }

                @Override
                public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                            boolean isInterface) {
                    if (!beginStep()) {
                        return;
                    }
                    handleMethodInsn(opcode, owner, name, descriptor);
                }

                @Override
                public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle,
                                                   Object... bootstrapMethodArguments) {
                    if (!beginStep()) {
                        return;
                    }
                    handleInvokeDynamic(name, descriptor, bootstrapMethodHandle, bootstrapMethodArguments);
                }

                @Override
                public void visitJumpInsn(int opcode, org.objectweb.asm.Label label) {
                    abort("branch instruction " + opcode);
                }

                @Override
                public void visitLdcInsn(Object value) {
                    if (!beginStep()) {
                        return;
                    }
                    if (value instanceof Type type) {
                        Class<?> loaded = classForType(type, loader);
                        push(loaded != null ? loaded : UNKNOWN);
                    } else if (value instanceof Handle || value instanceof ConstantDynamic) {
                        push(UNKNOWN);
                    } else {
                        push(value == null ? NULL : value);
                    }
                }

                @Override
                public void visitIincInsn(int var, int increment) {
                    if (!beginStep()) {
                        return;
                    }
                    Object current = resolveOrNull(locals.getOrDefault(var, UNKNOWN));
                    Integer intValue = current == UNKNOWN ? null : asInt(current);
                    if (intValue == null) {
                        locals.put(var, UNKNOWN);
                    } else {
                        locals.put(var, intValue + increment);
                    }
                }

                @Override
                public void visitTableSwitchInsn(int min, int max, org.objectweb.asm.Label dflt,
                                                 org.objectweb.asm.Label... labels) {
                    abort("table switch");
                }

                @Override
                public void visitLookupSwitchInsn(org.objectweb.asm.Label dflt, int[] keys,
                                                  org.objectweb.asm.Label[] labels) {
                    abort("lookup switch");
                }

                @Override
                public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
                    if (!beginStep()) {
                        return;
                    }
                    int[] dimensions = new int[numDimensions];
                    boolean known = true;
                    for (int i = numDimensions - 1; i >= 0; i--) {
                        Object dimension = resolveOrNull(pop());
                        Integer size = dimension == UNKNOWN ? null : asInt(dimension);
                        if (size == null || size < 0 || size > MAX_ARRAY_SIZE) {
                            known = false;
                        } else {
                            dimensions[i] = size;
                        }
                    }
                    Class<?> component = classForInternalName(descriptor, loader);
                    if (!known || component == null) {
                        push(UNKNOWN);
                        return;
                    }
                    try {
                        push(Array.newInstance(component, dimensions));
                    } catch (Throwable t) {
                        push(UNKNOWN);
                    }
                }
            };
        }

        private boolean beginStep() {
            if (aborted) {
                return false;
            }
            if (++steps > MAX_STEPS) {
                abort("step limit exceeded");
                return false;
            }
            return true;
        }

        private void abort(String reason) {
            if (!aborted) {
                aborted = true;
                result.aborted = true;
                stack.clear();
                HotReloadLog.debug("[bytecode] " + targetClass.getName() + " <clinit> evaluation stopped: " + reason);
            }
        }

        private void push(Object value) {
            stack.add(value == null ? NULL : value);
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

        private Object resolveValue(Object value) {
            Object current = value == null ? NULL : value;
            while (true) {
                if (current == UNKNOWN || current == NULL) {
                    return current;
                }
                if (current instanceof Deferred deferred) {
                    current = deferred.force();
                    continue;
                }
                if (current instanceof PendingNew pending) {
                    if (pending.instance == NOT_CREATED) {
                        if (pending.creation == null) {
                            return UNKNOWN;
                        }
                        Object created = resolveValue(pending.creation.force());
                        if (created == UNKNOWN || created == NULL) {
                            return UNKNOWN;
                        }
                        pending.instance = created;
                    }
                    return pending.instance;
                }
                return current;
            }
        }

        /** 解析为真实值（null 表示合法 null）；UNKNOWN 表示不可求值。 */
        private Object resolveOrNull(Object value) {
            Object resolved = resolveValue(value);
            if (resolved == UNKNOWN) {
                return UNKNOWN;
            }
            if (resolved == NULL) {
                return null;
            }
            return resolved;
        }

        private List<Object> popArgs(Type[] argumentTypes) {
            List<Object> args = new ArrayList<>(argumentTypes.length);
            for (int i = 0; i < argumentTypes.length; i++) {
                args.add(null);
            }
            for (int i = argumentTypes.length - 1; i >= 0; i--) {
                if (argumentTypes[i].getSize() == 2) {
                    // 宽类型在 JVM 栈占两个字，但解释器按一个值入栈，这里仍只弹一次
                }
                args.set(i, pop());
            }
            return args;
        }

        private void skipVoidCall(int opcode, Type[] argumentTypes) {
            popArgs(argumentTypes);
            if (opcode != Opcodes.INVOKESTATIC) {
                pop();
            }
        }

        // --------------------------------------------------------------
        // 字段指令
        // --------------------------------------------------------------

        private void handleGetStatic(String owner, String fieldName) {
            if (owner.equals(targetInternalName) && result.staticFieldValues.containsKey(fieldName)) {
                Object value = result.staticFieldValues.get(fieldName);
                if (value == UNRESOLVED) {
                    push(UNKNOWN);
                } else {
                    push(value == null ? NULL : value);
                }
                return;
            }
            Class<?> ownerClass = classForInternalName(owner, loader);
            if (ownerClass == null) {
                push(UNKNOWN);
                return;
            }
            Field field = findReadableField(ownerClass, fieldName);
            if (field == null) {
                push(UNKNOWN);
                return;
            }
            try {
                Object value = field.get(null);
                push(value == null ? NULL : value);
            } catch (Throwable t) {
                push(UNKNOWN);
            }
        }

        private void handlePutStatic(String owner, String fieldName) {
            Object raw = pop();
            Object resolved = resolveOrNull(raw);
            if (!owner.equals(targetInternalName)) {
                return;
            }
            result.staticFieldValues.put(fieldName,
                    resolved == UNKNOWN ? UNRESOLVED : resolved);
        }

        private void handleGetField(String fieldName) {
            Object target = resolveOrNull(pop());
            if (target == UNKNOWN || target == null) {
                push(UNKNOWN);
                return;
            }
            Field field = findReadableField(target.getClass(), fieldName);
            if (field == null) {
                push(UNKNOWN);
                return;
            }
            try {
                Object value = field.get(target);
                push(value == null ? NULL : value);
            } catch (Throwable t) {
                push(UNKNOWN);
            }
        }

        private void handlePutField(String fieldName) {
            Object rawValue = pop();
            Object target = resolveOrNull(pop());
            if (target == UNKNOWN || target == null) {
                return;
            }
            Field field = findReadableField(target.getClass(), fieldName);
            if (field == null) {
                return;
            }
            Object resolved = resolveOrNull(rawValue);
            if (resolved == UNKNOWN) {
                return;
            }
            Object coerced = coerceArg(resolved, field.getType());
            if (coerced == UNKNOWN) {
                return;
            }
            try {
                field.set(target, coerced);
            } catch (Throwable ignored) {
                // 初始化表达式中的字段写入失败不阻塞其它字段
            }
        }

        // --------------------------------------------------------------
        // 类型 / 数组指令
        // --------------------------------------------------------------

        private void handleANewArray(String descriptor) {
            Object countValue = resolveOrNull(pop());
            Integer count = countValue == UNKNOWN ? null : asInt(countValue);
            if (count == null || count < 0 || count > MAX_ARRAY_SIZE) {
                push(UNKNOWN);
                return;
            }
            Class<?> component = classForInternalName(descriptor, loader);
            if (component == null) {
                push(UNKNOWN);
                return;
            }
            try {
                push(Array.newInstance(component, count));
            } catch (Throwable t) {
                push(UNKNOWN);
            }
        }

        private void handleInstanceOf(String typeName) {
            Object value = resolveOrNull(pop());
            Class<?> type = classForInternalName(typeName, loader);
            if (value == UNKNOWN || type == null) {
                push(UNKNOWN);
                return;
            }
            push(value != null && type.isInstance(value) ? 1 : 0);
        }

        // --------------------------------------------------------------
        // 方法调用 / invokedynamic
        // --------------------------------------------------------------

        private void handleMethodInsn(int opcode, String owner, String name, String descriptor) {
            Type[] argumentTypes = Type.getArgumentTypes(descriptor);
            Type returnType = Type.getReturnType(descriptor);
            boolean isStatic = opcode == Opcodes.INVOKESTATIC;

            if ("<init>".equals(name)) {
                List<Object> rawArgs = popArgs(argumentTypes);
                Object receiver = pop();
                handleConstructor(owner, descriptor, receiver, rawArgs);
                return;
            }

            List<Object> rawArgs = popArgs(argumentTypes);
            Object receiver = isStatic ? null : pop();

            if (returnType.getSort() == Type.VOID) {
                // 语句级调用（如静态块里的副作用方法）不重复执行
                return;
            }
            Object capturedReceiver = receiver;
            push(new Deferred(() -> invokeMethodQuietly(
                    opcode, owner, name, descriptor, argumentTypes, capturedReceiver, rawArgs)));
        }

        private void handleConstructor(String owner, String descriptor, Object rawReceiver, List<Object> rawArgs) {
            Type[] argumentTypes = Type.getArgumentTypes(descriptor);
            ConstructorInvocation invocation = new ConstructorInvocation(owner, descriptor, argumentTypes.length);
            result.constructorInvocations.add(invocation);
            PendingNew pending = rawReceiver instanceof PendingNew p ? p : null;
            if (pending == null || !pending.ownerInternalName.equals(owner) || pending.creation != null) {
                return;
            }
            pending.creation = new Deferred(() -> {
                Object[] args = new Object[rawArgs.size()];
                boolean resolvable = true;
                for (int i = 0; i < rawArgs.size(); i++) {
                    Object value = resolveOrNull(rawArgs.get(i));
                    if (value == UNKNOWN) {
                        invocation.arguments[i] = UNRESOLVED;
                        resolvable = false;
                    } else {
                        invocation.arguments[i] = value;
                        args[i] = value;
                    }
                }
                if (!resolvable) {
                    return UNKNOWN;
                }
                Object instance = instantiate(owner, argumentTypes, args);
                if (instance != UNKNOWN && instance != NULL) {
                    invocation.instance = instance;
                }
                return instance;
            });
        }

        private Object invokeMethodQuietly(int opcode, String owner, String name, String descriptor,
                                           Type[] argumentTypes, Object rawReceiver, List<Object> rawArgs) {
            Object receiver = NULL;
            if (opcode != Opcodes.INVOKESTATIC) {
                receiver = resolveOrNull(rawReceiver);
                if (receiver == UNKNOWN) {
                    return UNKNOWN;
                }
            }
            Object[] args = new Object[rawArgs.size()];
            for (int i = 0; i < rawArgs.size(); i++) {
                Object value = resolveOrNull(rawArgs.get(i));
                if (value == UNKNOWN) {
                    return UNKNOWN;
                }
                args[i] = value;
            }
            Class<?> ownerClass = classForInternalName(owner, loader);
            if (ownerClass == null) {
                return UNKNOWN;
            }
            Class<?>[] paramTypes = typesToClasses(argumentTypes, loader);
            if (paramTypes == null) {
                return UNKNOWN;
            }
            Object[] coerced = coerceArgs(args, paramTypes);
            if (coerced == null) {
                return UNKNOWN;
            }
            try {
                if (opcode == Opcodes.INVOKESTATIC) {
                    Method method = findMethod(ownerClass, name, paramTypes, true);
                    if (method == null) {
                        return UNKNOWN;
                    }
                    Object value = method.invoke(null, coerced);
                    return value == null ? NULL : value;
                }
                Class<?> runtimeType = receiver != null ? receiver.getClass() : ownerClass;
                Method method;
                if (opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE) {
                    method = findMethod(runtimeType, name, paramTypes, false);
                } else {
                    method = findMethod(ownerClass, name, paramTypes, false);
                    if (method == null) {
                        method = findMethod(runtimeType, name, paramTypes, false);
                    }
                }
                if (method == null) {
                    return UNKNOWN;
                }
                if (Modifier.isStatic(method.getModifiers())) {
                    return UNKNOWN;
                }
                Object value = method.invoke(receiver, coerced);
                return value == null ? NULL : value;
            } catch (Throwable t) {
                HotReloadLog.debug("[bytecode] reflective call failed: "
                        + owner.replace('/', '.') + "." + name + descriptor + ": " + cause(t));
                return UNKNOWN;
            }
        }

        private void handleInvokeDynamic(String name, String descriptor, Handle bootstrapMethodHandle,
                                         Object... bootstrapMethodArguments) {
            Type[] argumentTypes = Type.getArgumentTypes(descriptor);
            Type returnType = Type.getReturnType(descriptor);
            List<Object> rawArgs = popArgs(argumentTypes);
            if (returnType.getSort() == Type.VOID) {
                return;
            }
            boolean stringConcat = bootstrapMethodHandle != null
                    && "java/lang/invoke/StringConcatFactory".equals(bootstrapMethodHandle.getOwner())
                    && ("makeConcat".equals(name) || "makeConcatWithConstants".equals(name));
            if (!stringConcat) {
                push(UNKNOWN);
                return;
            }
            Object recipe = bootstrapMethodArguments != null && bootstrapMethodArguments.length > 0
                    ? bootstrapMethodArguments[0] : null;
            Object[] constants = bootstrapMethodArguments == null
                    ? new Object[0] : bootstrapMethodArguments;
            push(new Deferred(() -> buildConcatenated(name, recipe, constants, rawArgs)));
        }

        private Object buildConcatenated(String name, Object recipe, Object[] constants, List<Object> rawArgs) {
            Object[] args = new Object[rawArgs.size()];
            for (int i = 0; i < rawArgs.size(); i++) {
                Object value = resolveOrNull(rawArgs.get(i));
                if (value == UNKNOWN) {
                    return UNKNOWN;
                }
                args[i] = value;
            }
            if ("makeConcat".equals(name)) {
                StringBuilder builder = new StringBuilder();
                for (Object arg : args) {
                    builder.append(stringify(arg));
                }
                return builder.toString();
            }
            if (!(recipe instanceof String pattern)) {
                return UNKNOWN;
            }
            StringBuilder builder = new StringBuilder();
            int argIndex = 0;
            int constIndex = 1;
            for (int i = 0; i < pattern.length(); i++) {
                char ch = pattern.charAt(i);
                if (ch == '\u0001') {
                    if (argIndex >= args.length) {
                        return UNKNOWN;
                    }
                    builder.append(stringify(args[argIndex++]));
                } else if (ch == '\u0002') {
                    if (constIndex >= constants.length) {
                        return UNKNOWN;
                    }
                    builder.append(stringify(constants[constIndex++]));
                } else {
                    builder.append(ch);
                }
            }
            return builder.toString();
        }

        private Object instantiate(String ownerInternalName, Type[] argumentTypes, Object[] args) {
            Class<?> ownerClass = classForInternalName(ownerInternalName, loader);
            if (ownerClass == null) {
                return UNKNOWN;
            }
            Class<?>[] paramTypes = typesToClasses(argumentTypes, loader);
            if (paramTypes == null) {
                return UNKNOWN;
            }
            Object[] coerced = coerceArgs(args, paramTypes);
            if (coerced == null) {
                return UNKNOWN;
            }
            try {
                Constructor<?> constructor = ownerClass.getDeclaredConstructor(paramTypes);
                constructor.setAccessible(true);
                return constructor.newInstance(coerced);
            } catch (Throwable t) {
                HotReloadLog.debug("[bytecode] constructor invocation failed: " + ownerClass.getName()
                        + Arrays.toString(paramTypes) + ": " + cause(t));
                return UNKNOWN;
            }
        }

        // --------------------------------------------------------------
        // 普通指令（常量/栈操作/算术/转换/数组）
        // --------------------------------------------------------------

        private void handleInsn(int opcode) {
            switch (opcode) {
                case Opcodes.NOP -> {
                }
                case Opcodes.ACONST_NULL -> push(NULL);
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

                // int 算术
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
                    Integer a = intOperand(pop());
                    push(a == null ? UNKNOWN : -a);
                }

                // long 算术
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
                    Long a = longOperand(pop());
                    push(a == null ? UNKNOWN : -a);
                }

                // float / double 算术
                case Opcodes.FADD -> floatBinary((a, b) -> a + b);
                case Opcodes.FSUB -> floatBinary((a, b) -> a - b);
                case Opcodes.FMUL -> floatBinary((a, b) -> a * b);
                case Opcodes.FDIV -> floatBinary((a, b) -> a / b);
                case Opcodes.FREM -> floatBinary((a, b) -> a % b);
                case Opcodes.FNEG -> {
                    Float a = floatOperand(pop());
                    push(a == null ? UNKNOWN : -a);
                }
                case Opcodes.DADD -> doubleBinary((a, b) -> a + b);
                case Opcodes.DSUB -> doubleBinary((a, b) -> a - b);
                case Opcodes.DMUL -> doubleBinary((a, b) -> a * b);
                case Opcodes.DDIV -> doubleBinary((a, b) -> a / b);
                case Opcodes.DREM -> doubleBinary((a, b) -> a % b);
                case Opcodes.DNEG -> {
                    Double a = doubleOperand(pop());
                    push(a == null ? UNKNOWN : -a);
                }

                // 比较
                case Opcodes.LCMP -> {
                    Long b = longOperand(pop());
                    Long a = longOperand(pop());
                    push(a == null || b == null ? UNKNOWN : Long.compare(a, b));
                }
                case Opcodes.FCMPL, Opcodes.FCMPG -> {
                    Float b = floatOperand(pop());
                    Float a = floatOperand(pop());
                    if (a == null || b == null) {
                        push(UNKNOWN);
                    } else if (Float.isNaN(a) || Float.isNaN(b)) {
                        push(opcode == Opcodes.FCMPG ? 1 : -1);
                    } else {
                        push(Float.compare(a, b));
                    }
                }
                case Opcodes.DCMPL, Opcodes.DCMPG -> {
                    Double b = doubleOperand(pop());
                    Double a = doubleOperand(pop());
                    if (a == null || b == null) {
                        push(UNKNOWN);
                    } else if (Double.isNaN(a) || Double.isNaN(b)) {
                        push(opcode == Opcodes.DCMPG ? 1 : -1);
                    } else {
                        push(Double.compare(a, b));
                    }
                }

                // 类型转换
                case Opcodes.I2L -> convertToLong();
                case Opcodes.I2F -> convertToFloat();
                case Opcodes.I2D -> convertToDouble();
                case Opcodes.L2I -> convertToInt();
                case Opcodes.L2F -> convertToFloat();
                case Opcodes.L2D -> convertToDouble();
                case Opcodes.F2I -> convertToInt();
                case Opcodes.F2L -> convertToLong();
                case Opcodes.F2D -> convertToDouble();
                case Opcodes.D2I -> convertToInt();
                case Opcodes.D2L -> convertToLong();
                case Opcodes.D2F -> convertToFloat();
                case Opcodes.I2B -> {
                    Integer a = intOperand(pop());
                    push(a == null ? UNKNOWN : (int) (byte) a.intValue());
                }
                case Opcodes.I2C -> {
                    Integer a = intOperand(pop());
                    push(a == null ? UNKNOWN : (int) (char) a.intValue());
                }
                case Opcodes.I2S -> {
                    Integer a = intOperand(pop());
                    push(a == null ? UNKNOWN : (int) (short) a.intValue());
                }

                // 数组
                case Opcodes.IALOAD, Opcodes.LALOAD, Opcodes.FALOAD, Opcodes.DALOAD, Opcodes.AALOAD,
                        Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD -> handleArrayLoad();
                case Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE, Opcodes.DASTORE, Opcodes.AASTORE,
                        Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE -> handleArrayStore();
                case Opcodes.ARRAYLENGTH -> {
                    Object array = resolveOrNull(pop());
                    if (array == UNKNOWN || array == null || !array.getClass().isArray()) {
                        push(UNKNOWN);
                    } else {
                        push(Array.getLength(array));
                    }
                }

                // return / 其它无栈效果指令
                case Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN,
                        Opcodes.ARETURN, Opcodes.RETURN -> {
                }
                case Opcodes.MONITORENTER, Opcodes.MONITOREXIT -> {
                }
                case Opcodes.ATHROW -> abort("athrow");
                default -> abort("unsupported opcode " + opcode);
            }
        }

        private void handleArrayLoad() {
            Object indexValue = resolveOrNull(pop());
            Object array = resolveOrNull(pop());
            Integer index = indexValue == UNKNOWN ? null : asInt(indexValue);
            if (array == UNKNOWN || array == null || !array.getClass().isArray()
                    || index == null || index < 0 || index >= Array.getLength(array)) {
                push(UNKNOWN);
                return;
            }
            try {
                Object value = Array.get(array, index);
                push(value == null ? NULL : value);
            } catch (Throwable t) {
                push(UNKNOWN);
            }
        }

        private void handleArrayStore() {
            Object rawValue = pop();
            Object indexValue = resolveOrNull(pop());
            Object array = resolveOrNull(pop());
            Integer index = indexValue == UNKNOWN ? null : asInt(indexValue);
            Object value = resolveOrNull(rawValue);
            if (array == UNKNOWN || array == null || !array.getClass().isArray()
                    || index == null || index < 0 || index >= Array.getLength(array) || value == UNKNOWN) {
                return;
            }
            Class<?> component = array.getClass().getComponentType();
            Object coerced = coerceArg(value, component);
            if (coerced == UNKNOWN) {
                return;
            }
            try {
                Array.set(array, index, coerced);
            } catch (Throwable ignored) {
                // 写入失败时数组元素保持未知/旧值
            }
        }

        private void intBinary(IntBinaryOperation operation) {
            Integer b = intOperand(pop());
            Integer a = intOperand(pop());
            if (a == null || b == null) {
                push(UNKNOWN);
                return;
            }
            Integer result = operation.apply(a, b);
            push(result == null ? UNKNOWN : result);
        }

        private void longBinary(LongBinaryOperation operation) {
            Long b = longOperand(pop());
            Long a = longOperand(pop());
            if (a == null || b == null) {
                push(UNKNOWN);
                return;
            }
            Long result = operation.apply(a, b);
            push(result == null ? UNKNOWN : result);
        }

        private void longShift(LongShiftOperation operation) {
            Integer b = intOperand(pop());
            Long a = longOperand(pop());
            if (a == null || b == null) {
                push(UNKNOWN);
                return;
            }
            Long result = operation.apply(a, b);
            push(result == null ? UNKNOWN : result);
        }

        private void floatBinary(FloatBinaryOperation operation) {
            Float b = floatOperand(pop());
            Float a = floatOperand(pop());
            if (a == null || b == null) {
                push(UNKNOWN);
                return;
            }
            push(operation.apply(a, b));
        }

        private void doubleBinary(DoubleBinaryOperation operation) {
            Double b = doubleOperand(pop());
            Double a = doubleOperand(pop());
            if (a == null || b == null) {
                push(UNKNOWN);
                return;
            }
            push(operation.apply(a, b));
        }

        private void convertToInt() {
            Object value = resolveOrNull(pop());
            if (value == UNKNOWN || value == null) {
                push(UNKNOWN);
                return;
            }
            if (value instanceof Number n) {
                push(n.intValue());
            } else if (value instanceof Character c) {
                push((int) c.charValue());
            } else if (value instanceof Boolean b) {
                push(b ? 1 : 0);
            } else {
                push(UNKNOWN);
            }
        }

        private void convertToLong() {
            Long value = longOperand(pop());
            push(value == null ? UNKNOWN : value);
        }

        private void convertToFloat() {
            Float value = floatOperand(pop());
            push(value == null ? UNKNOWN : value);
        }

        private void convertToDouble() {
            Double value = doubleOperand(pop());
            push(value == null ? UNKNOWN : value);
        }

        private boolean isWide(Object value) {
            Object resolved = resolveValue(value);
            return resolved instanceof Long || resolved instanceof Double;
        }

        private Integer intOperand(Object value) {
            Object resolved = resolveOrNull(value);
            return resolved == UNKNOWN ? null : asInt(resolved);
        }

        private Long longOperand(Object value) {
            Object resolved = resolveOrNull(value);
            return resolved == UNKNOWN ? null : asLong(resolved);
        }

        private Float floatOperand(Object value) {
            Object resolved = resolveOrNull(value);
            if (resolved == UNKNOWN || resolved == null) {
                return null;
            }
            if (resolved instanceof Number n) {
                return n.floatValue();
            }
            if (resolved instanceof Character c) {
                return (float) c.charValue();
            }
            return null;
        }

        private Double doubleOperand(Object value) {
            Object resolved = resolveOrNull(value);
            if (resolved == UNKNOWN || resolved == null) {
                return null;
            }
            if (resolved instanceof Number n) {
                return n.doubleValue();
            }
            if (resolved instanceof Character c) {
                return (double) c.charValue();
            }
            if (resolved instanceof Boolean b) {
                return b ? 1d : 0d;
            }
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 类型 / 方法 / 构造函数反射辅助
    // ------------------------------------------------------------------

    private interface IntBinaryOperation {
        Integer apply(int a, int b);
    }

    private interface LongBinaryOperation {
        Long apply(long a, long b);
    }

    private interface LongShiftOperation {
        Long apply(long a, int b);
    }

    private interface FloatBinaryOperation {
        float apply(float a, float b);
    }

    private interface DoubleBinaryOperation {
        double apply(double a, double b);
    }

    private static Class<?> primitiveArrayType(int operand) {
        return switch (operand) {
            case Opcodes.T_BOOLEAN -> boolean.class;
            case Opcodes.T_CHAR -> char.class;
            case Opcodes.T_FLOAT -> float.class;
            case Opcodes.T_DOUBLE -> double.class;
            case Opcodes.T_BYTE -> byte.class;
            case Opcodes.T_SHORT -> short.class;
            case Opcodes.T_INT -> int.class;
            case Opcodes.T_LONG -> long.class;
            default -> Object.class;
        };
    }

    private static Integer asInt(Object value) {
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

    private static String stringify(Object value) {
        return String.valueOf(value);
    }

    private static Field findReadableField(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                try {
                    field.setAccessible(true);
                } catch (Throwable ignored) {
                    // public 字段可能无需 setAccessible
                }
                return field;
            } catch (NoSuchFieldException ignored) {
                // 继续向父类查找
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> type, String name, Class<?>[] paramTypes, boolean staticOnly) {
        if (type == null) {
            return null;
        }
        try {
            Method method = type.getMethod(name, paramTypes);
            if (!staticOnly || Modifier.isStatic(method.getModifiers())) {
                try {
                    method.setAccessible(true);
                } catch (Throwable ignored) {
                    // public 方法可能无需 setAccessible
                }
                return method;
            }
        } catch (NoSuchMethodException ignored) {
            // 继续向父类/接口查找声明方法
        } catch (Throwable ignored) {
            // ignore
        }
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.getName().equals(name)
                        && Arrays.equals(method.getParameterTypes(), paramTypes)
                        && (!staticOnly || Modifier.isStatic(method.getModifiers()))) {
                    try {
                        method.setAccessible(true);
                    } catch (Throwable ignored) {
                        // ignore
                    }
                    return method;
                }
            }
        }
        List<Class<?>> interfaces = new ArrayList<>();
        collectInterfaces(type, interfaces);
        for (Class<?> itf : interfaces) {
            for (Method method : itf.getDeclaredMethods()) {
                if (method.getName().equals(name)
                        && Arrays.equals(method.getParameterTypes(), paramTypes)
                        && (!staticOnly || Modifier.isStatic(method.getModifiers()))) {
                    try {
                        method.setAccessible(true);
                    } catch (Throwable ignored) {
                        // ignore
                    }
                    return method;
                }
            }
        }
        return null;
    }

    private static void collectInterfaces(Class<?> type, List<Class<?>> result) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Class<?> itf : c.getInterfaces()) {
                if (!result.contains(itf)) {
                    result.add(itf);
                    collectInterfaces(itf, result);
                }
            }
        }
    }

    private static Class<?>[] typesToClasses(Type[] types, ClassLoader loader) {
        Class<?>[] classes = new Class<?>[types.length];
        for (int i = 0; i < types.length; i++) {
            Class<?> loaded = classForType(types[i], loader);
            if (loaded == null) {
                return null;
            }
            classes[i] = loaded;
        }
        return classes;
    }

    private static Object[] coerceArgs(Object[] args, Class<?>[] paramTypes) {
        Object[] result = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            Object coerced = coerceArg(args[i], paramTypes[i]);
            if (coerced == UNKNOWN) {
                return null;
            }
            result[i] = coerced;
        }
        return result;
    }

    /**
     * 把求值得到的值转换为目标参数/字段类型；不可转换时返回 {@link #UNKNOWN}。
     */
    private static Object coerceArg(Object value, Class<?> paramType) {
        if (paramType == int.class || paramType == Integer.class) {
            Integer result = value == null ? null : asInt(value);
            return result == null ? (value == null && paramType == Integer.class ? null : UNKNOWN) : result;
        }
        if (paramType == long.class || paramType == Long.class) {
            Long result = value == null ? null : asLong(value);
            return result == null ? (value == null && paramType == Long.class ? null : UNKNOWN) : result;
        }
        if (paramType == boolean.class || paramType == Boolean.class) {
            if (value == null) {
                return paramType == Boolean.class ? null : UNKNOWN;
            }
            if (value instanceof Boolean bool) {
                return bool;
            }
            if (value instanceof Number number) {
                return number.intValue() != 0;
            }
            if (value instanceof Character ch) {
                return ch != 0;
            }
            return UNKNOWN;
        }
        if (paramType == byte.class || paramType == Byte.class) {
            if (value == null) {
                return paramType == Byte.class ? null : UNKNOWN;
            }
            Integer result = asInt(value);
            return result == null ? UNKNOWN : (byte) result.intValue();
        }
        if (paramType == short.class || paramType == Short.class) {
            if (value == null) {
                return paramType == Short.class ? null : UNKNOWN;
            }
            Integer result = asInt(value);
            return result == null ? UNKNOWN : (short) result.intValue();
        }
        if (paramType == char.class || paramType == Character.class) {
            if (value == null) {
                return paramType == Character.class ? null : UNKNOWN;
            }
            if (value instanceof Character ch) {
                return ch;
            }
            Integer result = asInt(value);
            return result == null ? UNKNOWN : (char) result.intValue();
        }
        if (paramType == float.class || paramType == Float.class) {
            if (value == null) {
                return paramType == Float.class ? null : UNKNOWN;
            }
            if (value instanceof Number number) {
                return number.floatValue();
            }
            if (value instanceof Character ch) {
                return (float) ch.charValue();
            }
            return UNKNOWN;
        }
        if (paramType == double.class || paramType == Double.class) {
            if (value == null) {
                return paramType == Double.class ? null : UNKNOWN;
            }
            if (value instanceof Number number) {
                return number.doubleValue();
            }
            if (value instanceof Character ch) {
                return (double) ch.charValue();
            }
            return UNKNOWN;
        }
        if (paramType == void.class) {
            return UNKNOWN;
        }
        if (value == null || paramType.isInstance(value)) {
            return value;
        }
        return UNKNOWN;
    }

    private static Throwable cause(Throwable t) {
        Throwable cause = t.getCause();
        return cause != null ? cause : t;
    }
}
