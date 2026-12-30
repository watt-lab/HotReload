package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 静态字段初始值刷新器：类重定义后只更新"初始值真正发生变化"的静态字段，
 * 不重跑整个 {@code <clinit>}（避免静态块副作用），也不覆盖运行期被修改过的值。
 *
 * <p>变更判定比较"上一次从字节码解析到的初始值（基线）"与"本次解析到的初始值"：</p>
 * <ul>
 *   <li>初始值未变的字段在 {@code resetStatics=false} 时一律跳过，保留运行期当前值；</li>
 *   <li>{@code resetStatics=true} 时把所有可解析字段写回最新初始值；</li>
 *   <li>基线中没有的新字段（或首次刷新）按变更处理并写入；</li>
 *   <li>移除初始化表达式时仅更新基线、保持运行值。</li>
 * </ul>
 *
 * <p>初始值提取与求值委托给字节码求值器 {@code BytecodeValueEvaluator}（支持常量/算术/数组/字段/
 * 方法调用/构造器调用/字符串拼接等受限表达式）；无法求值或 {@code <clinit>} 求值被中止时保守跳过。
 * {@code static final} 字段优先通过 {@code UnsafeAccess} 写入，失败时回退反射并记录日志；
 * 单字段失败被隔离，不影响同批其它字段/类。</p>
 */
public final class StaticFieldRefresher {

    /** className -> 上一次解析到的静态字段初始值基线（值可为 {@code UNRESOLVED} 标记）。 */
    private static final Map<String, Map<String, Object>> LAST_FIELD_VALUES = new ConcurrentHashMap<>();

    /** 值无法转换为目标字段类型时的内部失败标记。 */
    private static final Object COERCE_FAILED = new Object();

    private final List<Path> watchRoots;
    private final boolean resetStatics;

    public StaticFieldRefresher(List<Path> watchRoots, boolean resetStatics) {
        this.watchRoots = List.copyOf(watchRoots);
        this.resetStatics = resetStatics;
    }

    /**
     * 对已重定义的类，解析并应用静态字段新初始值。
     */
    public void refresh(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        for (Class<?> cls : classes) {
            try {
                refreshClass(cls);
            } catch (Throwable t) {
                HotReloadLog.warn("[static-field] refresh failed for " + cls.getName() + ": " + t, t);
            }
        }
    }

    private void refreshClass(Class<?> cls) {
        if (cls == null || cls.isPrimitive() || cls.isArray() || cls.isInterface()) {
            return;
        }
        byte[] newBytes = readClassBytes(cls.getName());
        if (newBytes == null) {
            return;
        }

        // 用受限字节码求值器解析新类 <clinit>，得到本次静态字段初始值
        BytecodeValueEvaluator.EvaluationResult evaluation =
                BytecodeValueEvaluator.evaluate(newBytes, cls);
        if (evaluation.aborted) {
            // 求值不完整（分支 / try-catch / 步数上限等）：保守跳过整类，不覆盖运行值也不更新基线
            HotReloadLog.debug("[static-field] skip " + cls.getName()
                    + ": <clinit> evaluation aborted, keeping current static values");
            return;
        }
        Map<String, Object> newInitValues = evaluation.staticFieldValues;

        String key = cls.getName();
        Map<String, Object> oldBaseline = LAST_FIELD_VALUES.get(key);
        // 无论本次是否真正写入字段，都把本次解析结果写入基线（含 UNRESOLVED 标记），
        // 以便下次判断字段新增 / 初始值变化 / 移除初始化表达式。
        LAST_FIELD_VALUES.put(key, snapshotValues(newInitValues));

        int written = 0;
        int changedCount = 0;
        for (Field field : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            String fieldName = field.getName();
            if (!newInitValues.containsKey(fieldName)) {
                // 新字节码中该字段没有初始化表达式（或已被移除）：保持运行值，仅更新基线
                continue;
            }
            Object newValue = newInitValues.get(fieldName);
            if (newValue == BytecodeValueEvaluator.UNRESOLVED) {
                HotReloadLog.debug("[static-field] skip unresolved initializer for " + key + "."
                        + fieldName + " (keeping runtime value)");
                continue;
            }

            boolean baselineKnown = oldBaseline != null && oldBaseline.containsKey(fieldName);
            boolean changed = !baselineKnown || !equalsValue(oldBaseline.get(fieldName), newValue);
            if (!resetStatics && !changed) {
                // 初始值未变：不读取/不覆盖运行期当前值
                continue;
            }

            try {
                Object coerced = coerceValue(newValue, field.getType());
                if (coerced == COERCE_FAILED) {
                    HotReloadLog.warn("[static-field] incompatible initial value for " + key + "."
                            + fieldName + " (" + field.getType().getName() + "): " + describe(newValue));
                    continue;
                }
                // 运行期当前值仅用于日志
                Object runtimeBefore = readRuntimeValue(field);
                boolean ok = writeStaticField(field, coerced);
                if (!ok) {
                    continue;
                }
                written++;
                if (changed) {
                    changedCount++;
                    HotReloadLog.debug("[static-field] updated " + key + "." + fieldName
                            + ": " + describe(runtimeBefore) + " -> " + describe(coerced));
                }
            } catch (Throwable t) {
                // 单字段异常隔离，不影响同批其它字段/类
                HotReloadLog.warn("[static-field] cannot update " + key + "." + fieldName + ": " + t);
            }
        }
        if (written > 0) {
            HotReloadLog.info("[static-field] refreshed " + written + " static field(s) in " + key
                    + " (changed=" + changedCount + ", resetStatics=" + resetStatics + ")");
        }
    }

    // ------------------------------------------------------------------
    // 字段读写
    // ------------------------------------------------------------------

    private static Object readRuntimeValue(Field field) {
        try {
            field.setAccessible(true);
            return field.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean writeStaticField(Field field, Object value) {
        if (Modifier.isFinal(field.getModifiers())) {
            if (UnsafeAccess.putStatic(field, value)) {
                return true;
            }
            HotReloadLog.debug("[static-field] Unsafe write failed for final field "
                    + field.getDeclaringClass().getName() + "." + field.getName()
                    + "; falling back to reflection");
            try {
                field.setAccessible(true);
                field.set(null, value);
                return true;
            } catch (Throwable t) {
                HotReloadLog.warn("[static-field] cannot write final static field "
                        + field.getDeclaringClass().getName() + "." + field.getName() + ": " + t);
                return false;
            }
        }
        try {
            field.setAccessible(true);
            field.set(null, value);
            return true;
        } catch (Throwable t) {
            HotReloadLog.warn("[static-field] cannot write static field "
                    + field.getDeclaringClass().getName() + "." + field.getName() + ": " + t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 值转换 / 比较 / 基线快照
    // ------------------------------------------------------------------

    /**
     * 把求值结果转换为静态字段类型；不可转换时返回 {@link #COERCE_FAILED}。
     */
    private static Object coerceValue(Object value, Class<?> targetType) {
        if (value == null) {
            return targetType.isPrimitive() ? COERCE_FAILED : null;
        }
        if (targetType == int.class || targetType == Integer.class) {
            if (value instanceof Number n) {
                return n.intValue();
            }
            if (value instanceof Character c) {
                return (int) c.charValue();
            }
            if (value instanceof Boolean b) {
                return b ? 1 : 0;
            }
            return COERCE_FAILED;
        }
        if (targetType == long.class || targetType == Long.class) {
            if (value instanceof Number n) {
                return n.longValue();
            }
            if (value instanceof Character c) {
                return (long) c.charValue();
            }
            if (value instanceof Boolean b) {
                return b ? 1L : 0L;
            }
            return COERCE_FAILED;
        }
        if (targetType == float.class || targetType == Float.class) {
            if (value instanceof Number n) {
                return n.floatValue();
            }
            if (value instanceof Character c) {
                return (float) c.charValue();
            }
            return COERCE_FAILED;
        }
        if (targetType == double.class || targetType == Double.class) {
            if (value instanceof Number n) {
                return n.doubleValue();
            }
            if (value instanceof Character c) {
                return (double) c.charValue();
            }
            return COERCE_FAILED;
        }
        if (targetType == boolean.class || targetType == Boolean.class) {
            if (value instanceof Boolean b) {
                return b;
            }
            if (value instanceof Number n) {
                return n.intValue() != 0;
            }
            if (value instanceof Character c) {
                return c.charValue() != 0;
            }
            return COERCE_FAILED;
        }
        if (targetType == byte.class || targetType == Byte.class) {
            if (value instanceof Number n) {
                return n.byteValue();
            }
            if (value instanceof Character c) {
                return (byte) c.charValue();
            }
            return COERCE_FAILED;
        }
        if (targetType == short.class || targetType == Short.class) {
            if (value instanceof Number n) {
                return n.shortValue();
            }
            if (value instanceof Character c) {
                return (short) c.charValue();
            }
            return COERCE_FAILED;
        }
        if (targetType == char.class || targetType == Character.class) {
            if (value instanceof Character c) {
                return c;
            }
            if (value instanceof Number n) {
                return (char) n.intValue();
            }
            return COERCE_FAILED;
        }
        return targetType.isInstance(value) ? value : COERCE_FAILED;
    }

    private static boolean equalsValue(Object a, Object b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a == BytecodeValueEvaluator.UNRESOLVED || b == BytecodeValueEvaluator.UNRESOLVED) {
            return false;
        }
        if (a instanceof Number na && b instanceof Number nb) {
            if (na.getClass() == nb.getClass()) {
                return na.equals(nb);
            }
            try {
                return new java.math.BigDecimal(na.toString())
                        .compareTo(new java.math.BigDecimal(nb.toString())) == 0;
            } catch (NumberFormatException ignored) {
                return na.equals(nb);
            }
        }
        boolean aArray = a.getClass().isArray();
        boolean bArray = b.getClass().isArray();
        if (aArray || bArray) {
            return aArray && bArray && arraysEqual(a, b);
        }
        return a.equals(b);
    }

    private static boolean arraysEqual(Object a, Object b) {
        if (a instanceof boolean[] x && b instanceof boolean[] y) {
            return Arrays.equals(x, y);
        }
        if (a instanceof byte[] x && b instanceof byte[] y) {
            return Arrays.equals(x, y);
        }
        if (a instanceof short[] x && b instanceof short[] y) {
            return Arrays.equals(x, y);
        }
        if (a instanceof char[] x && b instanceof char[] y) {
            return Arrays.equals(x, y);
        }
        if (a instanceof int[] x && b instanceof int[] y) {
            return Arrays.equals(x, y);
        }
        if (a instanceof long[] x && b instanceof long[] y) {
            return Arrays.equals(x, y);
        }
        if (a instanceof float[] x && b instanceof float[] y) {
            return Arrays.equals(x, y);
        }
        if (a instanceof double[] x && b instanceof double[] y) {
            return Arrays.equals(x, y);
        }
        if (a instanceof Object[] x && b instanceof Object[] y) {
            return Arrays.deepEquals(x, y);
        }
        return false;
    }

    /**
     * 为基线生成快照，避免运行期对数组/可变集合的修改反过来污染基线（导致下一次误判为"初值变化"）。
     */
    private static Map<String, Object> snapshotValues(Map<String, Object> values) {
        Map<String, Object> snapshot = new LinkedHashMap<>(values.size());
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            snapshot.put(entry.getKey(), snapshotValue(entry.getValue()));
        }
        return snapshot;
    }

    private static Object snapshotValue(Object value) {
        if (value == null || value == BytecodeValueEvaluator.UNRESOLVED) {
            return value;
        }
        try {
            Class<?> type = value.getClass();
            if (type.isArray()) {
                int length = Array.getLength(value);
                Object copy = Array.newInstance(type.getComponentType(), length);
                System.arraycopy(value, 0, copy, 0, length);
                return copy;
            }
            if (value instanceof List<?> list) {
                return new ArrayList<>(list);
            }
            if (value instanceof Set<?> set) {
                return new LinkedHashSet<>(set);
            }
            if (value instanceof Map<?, ?> map) {
                return new LinkedHashMap<>(map);
            }
        } catch (Throwable ignored) {
            // 无法复制时退回原值（仅用于比较）
        }
        return value;
    }

    private static String describe(Object value) {
        if (value == null) {
            return "null";
        }
        if (value == BytecodeValueEvaluator.UNRESOLVED) {
            return "<unresolved>";
        }
        try {
            if (value.getClass().isArray()) {
                return value.getClass().getTypeName() + " length=" + Array.getLength(value);
            }
            return String.valueOf(value);
        } catch (Throwable t) {
            return value.getClass().getName();
        }
    }

    // ------------------------------------------------------------------
    // 辅助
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
}
