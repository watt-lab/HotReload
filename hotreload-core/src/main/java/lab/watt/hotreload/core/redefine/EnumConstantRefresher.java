package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;
import org.objectweb.asm.Type;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 枚举常量热重载：类重定义后保留已有常量的对象身份与 name/ordinal，
 * 按新的 {@code <clinit>} 实例化新增常量并同步已有常量的业务字段值。
 *
 * <p>枚举常量在 {@code <clinit>} 里通过 {@code new / ldc "NAME" / iconst ordinal /
 * ldc 业务参数 / invokespecial <init> / putstatic NAME} 实例化；标准重定义不会重跑
 * {@code <clinit>}。这里复用 {@link BytecodeValueEvaluator} 解析新类 {@code <clinit>}
 * 中所有枚举常量构造调用（名称、ordinal、owner 类、构造器 descriptor 与实参）：</p>
 * <ul>
 *   <li>新增常量：按解析到的实参匹配构造器实例化（匿名子类体常量从枚举类加载器加载
 *       {@code Enum$N} 后实例化），ordinal 续接已有常量；通过 {@link UnsafeAccess}
 *       写入 {@code static final} 常量字段与 {@code $VALUES} 数组；</li>
 *   <li>已有常量：用新构造参数构造临时"载体"实例，把载体的声明实例字段值经 Unsafe
 *       写入已存在常量实例（不替换原实例、不改 name/ordinal）；字段值未变化时不写入；</li>
 *   <li>失败隔离：单个常量实例化/字段写入失败仅告警并跳过，不影响其它常量与 {@code $VALUES}。</li>
 * </ul>
 */
public final class EnumConstantRefresher {

    private final List<Path> watchRoots;

    public EnumConstantRefresher(List<Path> watchRoots) {
        this.watchRoots = List.copyOf(watchRoots);
    }

    /**
     * 对已重定义的枚举类，补充新增枚举常量、同步已有常量字段并更新 {@code $VALUES} 数组。
     */
    public void refresh(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        for (Class<?> cls : classes) {
            if (!cls.isEnum()) {
                continue;
            }
            try {
                refreshEnum(cls);
            } catch (Throwable t) {
                HotReloadLog.warn("[enum] refresh failed for " + cls.getName() + ": " + t, t);
            }
        }
    }

    private void refreshEnum(Class<?> enumClass) {
        byte[] newBytes = readClassBytes(enumClass.getName());
        if (newBytes == null) {
            HotReloadLog.debug("[enum] class bytes not found for " + enumClass.getName());
            return;
        }

        BytecodeValueEvaluator.EvaluationResult result =
                BytecodeValueEvaluator.evaluate(newBytes, enumClass);
        List<ConstantDefinition> declared = extractConstants(result, enumClass);
        if (declared.isEmpty()) {
            HotReloadLog.debug("[enum] no enum constants parsed for " + enumClass.getName()
                    + (result.aborted ? " (evaluation aborted)" : ""));
            return;
        }

        Object[] existing = enumClass.getEnumConstants();
        if (existing == null) {
            HotReloadLog.debug("[enum] getEnumConstants returned null for " + enumClass.getName());
            return;
        }
        Map<String, Object> existingByName = new LinkedHashMap<>();
        for (Object constant : existing) {
            if (constant instanceof Enum<?> enumConstant) {
                existingByName.put(enumConstant.name(), constant);
            }
        }

        // 1) 已有常量：用新构造参数构造临时载体并把字段值同步到原实例（保持身份/name/ordinal）
        int updatedConstants = 0;
        for (ConstantDefinition definition : declared) {
            Object existingInstance = existingByName.get(definition.name);
            if (existingInstance == null) {
                continue;
            }
            if (syncExistingConstant(enumClass, definition, existingInstance)) {
                updatedConstants++;
            }
        }

        // 2) 新增常量：按声明顺序实例化（ordinal 续接已有常量）并写入静态字段
        Map<String, Object> added = new LinkedHashMap<>();
        int nextOrdinal = existing.length;
        for (ConstantDefinition definition : declared) {
            if (existingByName.containsKey(definition.name)) {
                continue;
            }
            try {
                Object instance = instantiateConstant(enumClass, definition, definition.name, nextOrdinal);
                if (instance == null) {
                    HotReloadLog.warn("[enum] skipped new constant " + enumClass.getName() + "."
                            + definition.name + ": cannot instantiate with "
                            + definition.ownerInternalName.replace('/', '.') + " " + definition.descriptor);
                    continue;
                }
                if (!writeNewConstantField(enumClass, definition.name, instance)) {
                    HotReloadLog.warn("[enum] skipped new constant " + enumClass.getName() + "."
                            + definition.name + ": static field write failed");
                    continue;
                }
                added.put(definition.name, instance);
                HotReloadLog.info("[enum] added constant " + enumClass.getName() + "."
                        + definition.name + " (ordinal=" + nextOrdinal + ")");
                nextOrdinal++;
            } catch (Throwable t) {
                HotReloadLog.warn("[enum] cannot add constant " + enumClass.getName() + "."
                        + definition.name + ": " + t, t);
            }
        }

        // 3) 更新 $VALUES（已有常量按原顺序 + 新增常量按声明顺序），并清理 Class 枚举缓存
        boolean valuesUpdated = false;
        if (!added.isEmpty()) {
            valuesUpdated = updateValuesArray(enumClass, existing, added.values());
            if (valuesUpdated) {
                clearEnumCaches(enumClass);
            }
        }

        if (!added.isEmpty() || updatedConstants > 0) {
            HotReloadLog.info("[enum] refreshed " + enumClass.getName() + " (added=" + added.size()
                    + ", updated=" + updatedConstants + ", existing=" + existing.length + " preserved)");
        } else {
            HotReloadLog.debug("[enum] no constant changes for " + enumClass.getName());
        }
    }

    // ------------------------------------------------------------------
    // <clinit> 枚举常量提取
    // ------------------------------------------------------------------

    private static List<ConstantDefinition> extractConstants(
            BytecodeValueEvaluator.EvaluationResult result, Class<?> enumClass) {
        String enumInternalName = enumClass.getName().replace('.', '/');
        List<ConstantDefinition> declared = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (BytecodeValueEvaluator.ConstructorInvocation invocation : result.constructorInvocations) {
            if (!isEnumConstantInvocation(invocation, enumInternalName)) {
                continue;
            }
            String name = (String) invocation.arguments[0];
            if (!seen.add(name)) {
                continue;
            }
            int declaredOrdinal = -1;
            if (invocation.arguments[1] instanceof Number number) {
                declaredOrdinal = number.intValue();
            }
            declared.add(new ConstantDefinition(name, declaredOrdinal, invocation.ownerInternalName,
                    invocation.descriptor, invocation.arguments.clone(), invocation.instance));
        }
        return declared;
    }

    /**
     * 识别枚举常量构造调用：owner 为枚举类本身或其匿名子类 {@code Enum$N}，
     * descriptor 以 {@code (Ljava/lang/String;I} 开头（枚举构造器隐含 name/ordinal 前缀参数）。
     * {@code <clinit>} 中其它对象的构造调用（如静态字段 new BigDecimal(...)）被忽略。
     */
    private static boolean isEnumConstantInvocation(
            BytecodeValueEvaluator.ConstructorInvocation invocation, String enumInternalName) {
        if (invocation.arguments.length < 2 || !(invocation.arguments[0] instanceof String)) {
            return false;
        }
        String owner = invocation.ownerInternalName;
        if (owner == null || invocation.descriptor == null) {
            return false;
        }
        boolean ownerMatches = owner.equals(enumInternalName) || isAnonymousSubclass(owner, enumInternalName);
        if (!ownerMatches) {
            return false;
        }
        return invocation.descriptor.startsWith("(Ljava/lang/String;I");
    }

    private static boolean isAnonymousSubclass(String ownerInternalName, String enumInternalName) {
        String prefix = enumInternalName + "$";
        if (!ownerInternalName.startsWith(prefix)) {
            return false;
        }
        String suffix = ownerInternalName.substring(prefix.length());
        if (suffix.isEmpty()) {
            return false;
        }
        for (int i = 0; i < suffix.length(); i++) {
            if (!Character.isDigit(suffix.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // 已有常量字段同步
    // ------------------------------------------------------------------

    private static boolean syncExistingConstant(Class<?> enumClass, ConstantDefinition definition,
                                                Object existingInstance) {
        Object carrier = definition.evaluatedInstance;
        if (carrier == null || carrier == BytecodeValueEvaluator.UNRESOLVED
                || carrier == existingInstance || !enumClass.isInstance(carrier)) {
            carrier = instantiateConstant(enumClass, definition, definition.name, definition.declaredOrdinal);
        }
        if (carrier == null) {
            HotReloadLog.warn("[enum] cannot build carrier for existing constant " + enumClass.getName()
                    + "." + definition.name + "; fields not updated");
            return false;
        }
        if (carrier == existingInstance) {
            return false;
        }
        int changed = copyFields(carrier.getClass(), carrier, existingInstance, enumClass, definition.name);
        if (changed > 0) {
            HotReloadLog.info("[enum] updated " + changed + " field(s) of " + enumClass.getName()
                    + "." + definition.name);
            return true;
        }
        return false;
    }

    /**
     * 把载体实例的声明实例字段值复制到已存在常量实例（沿继承链到 java.lang.Enum 前，
     * 跳过 static/synthetic 字段与 name/ordinal）。值相等时不写入，不产生副作用。
     */
    private static int copyFields(Class<?> carrierClass, Object carrier, Object target,
                                  Class<?> enumClass, String constantName) {
        int updated = 0;
        for (Class<?> type = carrierClass; type != null && type != Enum.class && type != Object.class;
             type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                int modifiers = field.getModifiers();
                String fieldName = field.getName();
                if (Modifier.isStatic(modifiers) || field.isSynthetic()) {
                    continue;
                }
                if ("name".equals(fieldName) || "ordinal".equals(fieldName) || "$VALUES".equals(fieldName)) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object newValue = field.get(carrier);
                    Object oldValue;
                    try {
                        oldValue = field.get(target);
                    } catch (IllegalArgumentException notApplicable) {
                        // 载体类上仅子类才有的字段不适用于既有实例，跳过
                        continue;
                    }
                    if (Objects.deepEquals(oldValue, newValue)) {
                        continue;
                    }
                    if (writeInstanceField(target, field, newValue)) {
                        updated++;
                    } else {
                        HotReloadLog.warn("[enum] cannot write field " + type.getName() + "." + fieldName
                                + " on " + enumClass.getName() + "." + constantName);
                    }
                } catch (Throwable t) {
                    HotReloadLog.warn("[enum] cannot sync field " + type.getName() + "." + fieldName
                            + " on " + enumClass.getName() + "." + constantName + ": " + t, t);
                }
            }
        }
        return updated;
    }

    // ------------------------------------------------------------------
    // 实例化
    // ------------------------------------------------------------------

    /**
     * 按解析到的构造参数实例化枚举常量。{@code name}/{@code ordinal} 使用调用方传入值
     * （新增常量 ordinal 续接已有常量），其余业务参数按 descriptor 类型强制转换。
     */
    private static Object instantiateConstant(Class<?> enumClass, ConstantDefinition definition,
                                              String name, int ordinal) {
        Class<?> ownerClass = resolveOwnerClass(enumClass, definition.ownerInternalName);
        if (ownerClass == null) {
            HotReloadLog.debug("[enum] owner class not loaded: "
                    + definition.ownerInternalName.replace('/', '.') + " for "
                    + enumClass.getName() + "." + name);
            return null;
        }
        Type[] argumentTypes;
        try {
            argumentTypes = Type.getArgumentTypes(definition.descriptor);
        } catch (Throwable t) {
            HotReloadLog.debug("[enum] invalid constructor descriptor for " + enumClass.getName() + "."
                    + name + ": " + definition.descriptor);
            return null;
        }
        if (argumentTypes.length < 2 || argumentTypes.length != definition.arguments.length) {
            HotReloadLog.debug("[enum] constructor argument count mismatch for " + enumClass.getName() + "." + name);
            return null;
        }

        ClassLoader loader = enumClass.getClassLoader();
        Class<?>[] parameterTypes = new Class<?>[argumentTypes.length];
        Object[] args = new Object[argumentTypes.length];
        for (int i = 0; i < argumentTypes.length; i++) {
            Class<?> parameterType = BytecodeValueEvaluator.classForType(argumentTypes[i], loader);
            if (parameterType == null) {
                HotReloadLog.debug("[enum] cannot resolve constructor parameter type #" + i + " for "
                        + enumClass.getName() + "." + name);
                return null;
            }
            parameterTypes[i] = parameterType;
            Object raw;
            if (i == 0) {
                raw = name;
            } else if (i == 1) {
                raw = ordinal;
            } else {
                raw = definition.arguments[i];
            }
            Object coerced = coerceArgument(raw, parameterType);
            if (coerced == BytecodeValueEvaluator.UNRESOLVED) {
                HotReloadLog.debug("[enum] unresolved constructor argument #" + i + " for "
                        + enumClass.getName() + "." + name);
                return null;
            }
            args[i] = coerced;
        }

        try {
            Constructor<?> constructor = ownerClass.getDeclaredConstructor(parameterTypes);
            constructor.setAccessible(true);
            return invokeEnumConstructor(ownerClass, constructor, args);
        } catch (Throwable t) {
            HotReloadLog.debug("[enum] cannot instantiate " + enumClass.getName() + "." + name
                    + " via " + ownerClass.getName() + ": " + t);
            return null;
        }
    }

    private static Class<?> resolveOwnerClass(Class<?> enumClass, String ownerInternalName) {
        if (ownerInternalName == null || ownerInternalName.isEmpty()) {
            return null;
        }
        String dotted = ownerInternalName.replace('/', '.');
        if (dotted.equals(enumClass.getName())) {
            return enumClass;
        }
        try {
            return Class.forName(dotted, false, enumClass.getClassLoader());
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 枚举类及其匿名子类带 ACC_ENUM 标记，{@link Constructor#newInstance} 会拒绝
     * （"Cannot reflectively create enum objects"），这里经 MethodHandles 调用构造器。
     */
    private static Object invokeEnumConstructor(Class<?> ownerClass, Constructor<?> constructor, Object[] args)
            throws Throwable {
        MethodHandle handle;
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(ownerClass, MethodHandles.lookup());
            handle = lookup.unreflectConstructor(constructor);
        } catch (Throwable t) {
            // 命名模块未开放包时退回已 setAccessible 的构造器
            handle = MethodHandles.lookup().unreflectConstructor(constructor);
        }
        return handle.invokeWithArguments(args);
    }

    // ------------------------------------------------------------------
    // 写入（Unsafe 优先，失败回退反射）
    // ------------------------------------------------------------------

    private static boolean writeNewConstantField(Class<?> enumClass, String name, Object instance) {
        Field field;
        try {
            field = enumClass.getDeclaredField(name);
        } catch (NoSuchFieldException e) {
            // 未经结构重定义（例如普通 JDK 或非 JBR 场景）时加载类上没有新字段；
            // 仍把常量放入 $VALUES，使其可经 values()/valueOf 获取。
            HotReloadLog.debug("[enum] static field " + enumClass.getName() + "." + name
                    + " not present on loaded class; exposing constant via $VALUES only");
            return true;
        } catch (Throwable t) {
            HotReloadLog.warn("[enum] cannot resolve static field " + enumClass.getName() + "." + name + ": " + t);
            return false;
        }
        return writeStaticField(field, instance);
    }

    private static boolean writeStaticField(Field field, Object value) {
        if (UnsafeAccess.putStatic(field, value)) {
            return true;
        }
        try {
            field.setAccessible(true);
            field.set(null, value);
            HotReloadLog.debug("[enum] wrote static field " + field.getDeclaringClass().getName() + "."
                    + field.getName() + " via reflection fallback");
            return true;
        } catch (Throwable t) {
            HotReloadLog.debug("[enum] static field write failed for " + field.getDeclaringClass().getName()
                    + "." + field.getName() + ": " + t);
            return false;
        }
    }

    private static boolean writeInstanceField(Object target, Field field, Object value) {
        if (UnsafeAccess.putInstance(target, field, value)) {
            return true;
        }
        try {
            field.setAccessible(true);
            field.set(target, value);
            HotReloadLog.debug("[enum] wrote instance field " + field.getDeclaringClass().getName() + "."
                    + field.getName() + " via reflection fallback");
            return true;
        } catch (Throwable t) {
            HotReloadLog.debug("[enum] instance field write failed for " + field.getDeclaringClass().getName()
                    + "." + field.getName() + ": " + t);
            return false;
        }
    }

    private static boolean updateValuesArray(Class<?> enumClass, Object[] existing, Collection<Object> added) {
        Field valuesField = findValuesField(enumClass);
        if (valuesField == null) {
            HotReloadLog.debug("[enum] no $VALUES field on " + enumClass.getName() + "; skipping array update");
            return false;
        }
        try {
            Object updated = Array.newInstance(enumClass, existing.length + added.size());
            for (int i = 0; i < existing.length; i++) {
                Array.set(updated, i, existing[i]);
            }
            int index = existing.length;
            for (Object constant : added) {
                Array.set(updated, index++, constant);
            }
            if (!writeStaticField(valuesField, updated)) {
                HotReloadLog.warn("[enum] cannot update $VALUES for " + enumClass.getName());
                return false;
            }
            return true;
        } catch (Throwable t) {
            HotReloadLog.warn("[enum] cannot update $VALUES for " + enumClass.getName() + ": " + t, t);
            return false;
        }
    }

    private static Field findValuesField(Class<?> enumClass) {
        Field field;
        try {
            field = enumClass.getDeclaredField("$VALUES");
        } catch (NoSuchFieldException ignored) {
            return null;
        } catch (Throwable t) {
            HotReloadLog.debug("[enum] cannot access $VALUES on " + enumClass.getName() + ": " + t);
            return null;
        }
        if (!Modifier.isStatic(field.getModifiers())) {
            return null;
        }
        try {
            field.setAccessible(true);
        } catch (Throwable ignored) {
            // Unsafe 写入不依赖 setAccessible
        }
        return field;
    }

    /**
     * 清除 {@link Class} 内部缓存的枚举常量数组与名称目录（{@code enumConstants} /
     * {@code enumConstantDirectory}），否则新增常量在 {@code valueOf}/{@code EnumMap}/
     * {@code getEnumConstants} 中不可见。
     */
    private static void clearEnumCaches(Class<?> enumClass) {
        resetClassCache(enumClass, "enumConstants");
        resetClassCache(enumClass, "enumConstantDirectory");
    }

    private static void resetClassCache(Class<?> enumClass, String cacheFieldName) {
        Field field;
        try {
            field = Class.class.getDeclaredField(cacheFieldName);
        } catch (Throwable t) {
            HotReloadLog.debug("[enum] cannot locate java.lang.Class." + cacheFieldName + ": " + t);
            return;
        }
        if (UnsafeAccess.putInstance(enumClass, field, null)) {
            return;
        }
        try {
            field.setAccessible(true);
            field.set(enumClass, null);
        } catch (Throwable t) {
            HotReloadLog.debug("[enum] cannot reset java.lang.Class." + cacheFieldName + " for "
                    + enumClass.getName() + ": " + t);
        }
    }

    // ------------------------------------------------------------------
    // 参数类型转换
    // ------------------------------------------------------------------

    private static Object coerceArgument(Object value, Class<?> targetType) {
        if (value == BytecodeValueEvaluator.UNRESOLVED) {
            return BytecodeValueEvaluator.UNRESOLVED;
        }
        if (targetType == int.class || targetType == Integer.class) {
            if (value == null) {
                return targetType == Integer.class ? null : BytecodeValueEvaluator.UNRESOLVED;
            }
            Integer converted = toInt(value);
            return converted == null ? BytecodeValueEvaluator.UNRESOLVED : converted;
        }
        if (targetType == long.class || targetType == Long.class) {
            if (value == null) {
                return targetType == Long.class ? null : BytecodeValueEvaluator.UNRESOLVED;
            }
            Long converted = toLong(value);
            return converted == null ? BytecodeValueEvaluator.UNRESOLVED : converted;
        }
        if (targetType == float.class || targetType == Float.class) {
            if (value == null) {
                return targetType == Float.class ? null : BytecodeValueEvaluator.UNRESOLVED;
            }
            Float converted = toFloat(value);
            return converted == null ? BytecodeValueEvaluator.UNRESOLVED : converted;
        }
        if (targetType == double.class || targetType == Double.class) {
            if (value == null) {
                return targetType == Double.class ? null : BytecodeValueEvaluator.UNRESOLVED;
            }
            Double converted = toDouble(value);
            return converted == null ? BytecodeValueEvaluator.UNRESOLVED : converted;
        }
        if (targetType == boolean.class || targetType == Boolean.class) {
            if (value == null) {
                return targetType == Boolean.class ? null : BytecodeValueEvaluator.UNRESOLVED;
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
            return BytecodeValueEvaluator.UNRESOLVED;
        }
        if (targetType == byte.class || targetType == Byte.class) {
            if (value == null) {
                return targetType == Byte.class ? null : BytecodeValueEvaluator.UNRESOLVED;
            }
            Integer converted = toInt(value);
            return converted == null ? BytecodeValueEvaluator.UNRESOLVED : (byte) converted.intValue();
        }
        if (targetType == short.class || targetType == Short.class) {
            if (value == null) {
                return targetType == Short.class ? null : BytecodeValueEvaluator.UNRESOLVED;
            }
            Integer converted = toInt(value);
            return converted == null ? BytecodeValueEvaluator.UNRESOLVED : (short) converted.intValue();
        }
        if (targetType == char.class || targetType == Character.class) {
            if (value == null) {
                return targetType == Character.class ? null : BytecodeValueEvaluator.UNRESOLVED;
            }
            if (value instanceof Character ch) {
                return ch;
            }
            Integer converted = toInt(value);
            return converted == null ? BytecodeValueEvaluator.UNRESOLVED : (char) converted.intValue();
        }
        if (targetType == void.class) {
            return BytecodeValueEvaluator.UNRESOLVED;
        }
        if (value == null) {
            return null;
        }
        if (targetType.isInstance(value)) {
            return value;
        }
        return BytecodeValueEvaluator.UNRESOLVED;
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

    // ------------------------------------------------------------------
    // 字节码读取 / 模型
    // ------------------------------------------------------------------

    private byte[] readClassBytes(String className) {
        String relative = className.replace('.', '/') + ".class";
        for (Path root : watchRoots) {
            Path candidate = root.resolve(relative);
            if (Files.isRegularFile(candidate)) {
                try {
                    return Files.readAllBytes(candidate);
                } catch (Exception e) {
                    return null;
                }
            }
        }
        return null;
    }

    /**
     * 从新类 {@code <clinit>} 解析出的一个枚举常量定义。
     */
    private static final class ConstantDefinition {
        final String name;
        final int declaredOrdinal;
        final String ownerInternalName;
        final String descriptor;
        final Object[] arguments;
        final Object evaluatedInstance;

        ConstantDefinition(String name, int declaredOrdinal, String ownerInternalName, String descriptor,
                           Object[] arguments, Object evaluatedInstance) {
            this.name = name;
            this.declaredOrdinal = declaredOrdinal;
            this.ownerInternalName = ownerInternalName;
            this.descriptor = descriptor;
            this.arguments = arguments;
            this.evaluatedInstance = evaluatedInstance;
        }
    }
}
