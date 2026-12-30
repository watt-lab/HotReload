package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * sun.misc.Unsafe 包装（包内私有）：JDK 17 下反射无法写入 static final / final 字段，
 * 这里通过 {@code theUnsafe} 获取 Unsafe 实例并按其类型调用 put 系列方法。
 *
 * <p>Unsafe 不可用（或写入失败）时返回 {@code false} 作为失败标记，由上层回退反射并记日志。</p>
 */
final class UnsafeAccess {

    private static final Object UNSAFE;
    private static final Method STATIC_FIELD_BASE;
    private static final Method STATIC_FIELD_OFFSET;
    private static final Method OBJECT_FIELD_OFFSET;
    private static final Method PUT_OBJECT;
    private static final Method PUT_BOOLEAN;
    private static final Method PUT_BYTE;
    private static final Method PUT_SHORT;
    private static final Method PUT_CHAR;
    private static final Method PUT_INT;
    private static final Method PUT_LONG;
    private static final Method PUT_FLOAT;
    private static final Method PUT_DOUBLE;

    static {
        Object unsafe = null;
        Method staticFieldBase = null;
        Method staticFieldOffset = null;
        Method objectFieldOffset = null;
        Method putObject = null;
        Method putBoolean = null;
        Method putByte = null;
        Method putShort = null;
        Method putChar = null;
        Method putInt = null;
        Method putLong = null;
        Method putFloat = null;
        Method putDouble = null;
        try {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            unsafe = theUnsafe.get(null);
            staticFieldBase = unsafeClass.getMethod("staticFieldBase", Field.class);
            staticFieldOffset = unsafeClass.getMethod("staticFieldOffset", Field.class);
            objectFieldOffset = unsafeClass.getMethod("objectFieldOffset", Field.class);
            putObject = unsafeClass.getMethod("putObject", Object.class, long.class, Object.class);
            putBoolean = unsafeClass.getMethod("putBoolean", Object.class, long.class, boolean.class);
            putByte = unsafeClass.getMethod("putByte", Object.class, long.class, byte.class);
            putShort = unsafeClass.getMethod("putShort", Object.class, long.class, short.class);
            putChar = unsafeClass.getMethod("putChar", Object.class, long.class, char.class);
            putInt = unsafeClass.getMethod("putInt", Object.class, long.class, int.class);
            putLong = unsafeClass.getMethod("putLong", Object.class, long.class, long.class);
            putFloat = unsafeClass.getMethod("putFloat", Object.class, long.class, float.class);
            putDouble = unsafeClass.getMethod("putDouble", Object.class, long.class, double.class);
        } catch (Throwable t) {
            HotReloadLog.debug("[unsafe] sun.misc.Unsafe unavailable: " + t);
            unsafe = null;
        }
        UNSAFE = unsafe;
        STATIC_FIELD_BASE = staticFieldBase;
        STATIC_FIELD_OFFSET = staticFieldOffset;
        OBJECT_FIELD_OFFSET = objectFieldOffset;
        PUT_OBJECT = putObject;
        PUT_BOOLEAN = putBoolean;
        PUT_BYTE = putByte;
        PUT_SHORT = putShort;
        PUT_CHAR = putChar;
        PUT_INT = putInt;
        PUT_LONG = putLong;
        PUT_FLOAT = putFloat;
        PUT_DOUBLE = putDouble;
    }

    private UnsafeAccess() {
    }

    static boolean isAvailable() {
        return UNSAFE != null && STATIC_FIELD_BASE != null && PUT_OBJECT != null;
    }

    /**
     * 用 Unsafe 写入 static 字段（可写 static final），成功返回 true。
     */
    static boolean putStatic(Field field, Object value) {
        if (!isAvailable() || field == null) {
            return false;
        }
        try {
            Object base = STATIC_FIELD_BASE.invoke(UNSAFE, field);
            long offset = ((Number) STATIC_FIELD_OFFSET.invoke(UNSAFE, field)).longValue();
            put(base, offset, field.getType(), value);
            return true;
        } catch (Throwable t) {
            HotReloadLog.debug("[unsafe] static write failed for " + field.getDeclaringClass().getName()
                    + "." + field.getName() + ": " + cause(t));
            return false;
        }
    }

    /**
     * 用 Unsafe 写入实例字段（可写 final 实例字段），成功返回 true。
     */
    static boolean putInstance(Object target, Field field, Object value) {
        if (!isAvailable() || target == null || field == null) {
            return false;
        }
        try {
            long offset = ((Number) OBJECT_FIELD_OFFSET.invoke(UNSAFE, field)).longValue();
            put(target, offset, field.getType(), value);
            return true;
        } catch (Throwable t) {
            HotReloadLog.debug("[unsafe] instance write failed for " + field.getDeclaringClass().getName()
                    + "." + field.getName() + ": " + cause(t));
            return false;
        }
    }

    private static void put(Object base, long offset, Class<?> type, Object value) throws Throwable {
        if (type == int.class) {
            PUT_INT.invoke(UNSAFE, base, offset, toNumber(value).intValue());
        } else if (type == long.class) {
            PUT_LONG.invoke(UNSAFE, base, offset, toNumber(value).longValue());
        } else if (type == float.class) {
            PUT_FLOAT.invoke(UNSAFE, base, offset, toNumber(value).floatValue());
        } else if (type == double.class) {
            PUT_DOUBLE.invoke(UNSAFE, base, offset, toNumber(value).doubleValue());
        } else if (type == boolean.class) {
            PUT_BOOLEAN.invoke(UNSAFE, base, offset, toBoolean(value));
        } else if (type == byte.class) {
            PUT_BYTE.invoke(UNSAFE, base, offset, toNumber(value).byteValue());
        } else if (type == short.class) {
            PUT_SHORT.invoke(UNSAFE, base, offset, toNumber(value).shortValue());
        } else if (type == char.class) {
            PUT_CHAR.invoke(UNSAFE, base, offset, toChar(value));
        } else {
            if (value != null && !type.isInstance(value)) {
                throw new IllegalArgumentException("value type " + value.getClass().getName()
                        + " is not assignable to " + type.getName());
            }
            PUT_OBJECT.invoke(UNSAFE, base, offset, value);
        }
    }

    private static Number toNumber(Object value) {
        if (value instanceof Number number) {
            return number;
        }
        if (value instanceof Character ch) {
            return (int) ch;
        }
        if (value instanceof Boolean bool) {
            return bool ? 1 : 0;
        }
        if (value == null) {
            return 0;
        }
        return new java.math.BigDecimal(String.valueOf(value));
    }

    private static boolean toBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        if (value instanceof Character ch) {
            return ch != 0;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private static char toChar(Object value) {
        if (value instanceof Character ch) {
            return ch;
        }
        if (value instanceof Number number) {
            return (char) number.intValue();
        }
        if (value instanceof Boolean bool) {
            return (char) (bool ? 1 : 0);
        }
        return 0;
    }

    private static Throwable cause(Throwable t) {
        Throwable cause = t.getCause();
        return cause != null ? cause : t;
    }
}
