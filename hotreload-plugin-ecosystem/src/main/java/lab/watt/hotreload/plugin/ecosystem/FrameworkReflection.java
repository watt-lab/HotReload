package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.core.HotReloadLog;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 框架适配器共享反射工具：类存在守卫加载、字段/方法查找、changed class 键匹配与活跃 Spring 上下文读取。
 *
 * <p>所有框架依赖都通过 {@link #loadClass(String)} 守卫，缺失时返回 {@code null} 由调用方安静跳过。</p>
 */
final class FrameworkReflection {

    private static final String SPRING_CONTEXT_REGISTRY =
            "lab.watt.hotreload.plugin.spring.SpringContextRegistry";

    private FrameworkReflection() {
    }

    static Class<?> loadClass(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        ClassLoader tccl = null;
        try {
            tccl = Thread.currentThread().getContextClassLoader();
        } catch (Throwable ignored) {
            // ignore
        }
        if (tccl != null) {
            try {
                return Class.forName(name, false, tccl);
            } catch (Throwable ignored) {
                // try next loader
            }
        }
        ClassLoader own = FrameworkReflection.class.getClassLoader();
        if (own != null && own != tccl) {
            try {
                return Class.forName(name, false, own);
            } catch (Throwable ignored) {
                // try next loader
            }
        }
        try {
            return Class.forName(name, false, ClassLoader.getSystemClassLoader());
        } catch (Throwable ignored) {
            // try bootstrap loader
        }
        try {
            return Class.forName(name, false, null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Throwable unwrap(Throwable t) {
        Throwable current = t;
        while (current instanceof InvocationTargetException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    static List<Field> allFields(Class<?> type) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                Collections.addAll(fields, current.getDeclaredFields());
            } catch (Throwable ignored) {
                // 单个类字段不可读取时跳过
            }
        }
        return fields;
    }

    static Field findField(Class<?> type, String name) {
        if (type == null || name == null) {
            return null;
        }
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // continue up the hierarchy
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    static Method findNoArgMethod(Class<?> type, String name) {
        return findMethod(type, name);
    }

    static Method findMethod(Class<?> type, String name, Class<?>... paramTypes) {
        if (type == null || name == null) {
            return null;
        }
        try {
            Method method = type.getMethod(name, paramTypes);
            if (method.getParameterCount() == paramTypes.length) {
                return method;
            }
        } catch (Throwable ignored) {
            // fall through to declared methods
        }
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name, paramTypes);
                if (method.getParameterCount() == paramTypes.length) {
                    return method;
                }
            } catch (NoSuchMethodException ignored) {
                // continue up the hierarchy
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    static void makeAccessible(Method method) {
        if (method == null) {
            return;
        }
        try {
            method.setAccessible(true);
        } catch (Throwable ignored) {
            // public method may still be invokable
        }
    }

    /**
     * 调用静态无参方法；方法不存在返回 {@code null}，目标方法抛出异常时向上抛出（由入口隔离）。
     */
    static Object invokeStaticNoArg(Class<?> type, String methodName) throws Exception {
        if (type == null) {
            return null;
        }
        Method method = findNoArgMethod(type, methodName);
        if (method == null) {
            return null;
        }
        makeAccessible(method);
        return invoke(null, method);
    }

    /**
     * 调用实例无参方法；方法不存在返回 {@code null}。
     */
    static Object invokeNoArg(Object target, String methodName) throws Exception {
        if (target == null) {
            return null;
        }
        Method method = findNoArgMethod(target.getClass(), methodName);
        if (method == null) {
            return null;
        }
        makeAccessible(method);
        return invoke(target, method);
    }

    /**
     * 调用单参数实例方法；方法不存在返回 {@code null}。
     */
    static Object invokeWithArg(Object target, String methodName, Class<?> paramType, Object arg) throws Exception {
        if (target == null) {
            return null;
        }
        Method method = findMethod(target.getClass(), methodName, paramType);
        if (method == null) {
            return null;
        }
        makeAccessible(method);
        return invoke(target, method, arg);
    }

    private static Object invoke(Object target, Method method, Object... args) throws Exception {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = unwrap(e);
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw e;
        }
    }

    static boolean isJdkType(Class<?> type) {
        if (type == null) {
            return true;
        }
        if (type.isPrimitive() || type.isEnum() || type.isArray()) {
            return true;
        }
        String name = type.getName();
        return name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.")
                || name.startsWith("sun.") || name.startsWith("com.sun.");
    }

    /**
     * 判断 Map key 是否指向 changed class：支持 {@code Class}、{@code Method}/{@code Constructor}/{@code Field}
     * 以及字符串形式的类名（点分/斜杠内部名，可带成员后缀如 {@code #method}、{@code .field}）。
     */
    static boolean keyMatchesChanged(Object key, Collection<Class<?>> changed) {
        if (key == null || changed == null || changed.isEmpty()) {
            return false;
        }
        if (key instanceof Class<?> clazz) {
            return changed.contains(clazz);
        }
        if (key instanceof Method method) {
            return changed.contains(method.getDeclaringClass());
        }
        if (key instanceof Constructor<?> constructor) {
            return changed.contains(constructor.getDeclaringClass());
        }
        if (key instanceof Field field) {
            return changed.contains(field.getDeclaringClass());
        }
        if (key instanceof CharSequence text) {
            String value = text.toString();
            for (Class<?> clazz : changed) {
                if (clazz == null) {
                    continue;
                }
                String name = clazz.getName();
                String internal = name.replace('.', '/');
                if (value.equals(name) || value.equals(internal)
                        || value.startsWith(name + "#") || value.startsWith(name + ".")
                        || value.startsWith(name + "/") || value.startsWith(internal + "#")
                        || value.startsWith(internal + "/")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 从 Map 中移除 key 指向 changed class 的条目，返回移除条数；不可变/异常 Map 静默返回已移除条数。
     */
    static int removeChangedKeys(Map<?, ?> map, Collection<Class<?>> changed) {
        if (map == null || map.isEmpty() || changed == null || changed.isEmpty()) {
            return 0;
        }
        int removed = 0;
        try {
            Iterator<? extends Map.Entry<?, ?>> iterator = map.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<?, ?> entry = iterator.next();
                if (keyMatchesChanged(entry.getKey(), changed)) {
                    iterator.remove();
                    removed++;
                }
            }
        } catch (Throwable ignored) {
            // 不可变或并发修改异常：返回已移除数量
        }
        return removed;
    }

    /**
     * 反射读取活跃 Spring 上下文（{@code SpringContextRegistry.getActiveContexts()} 不在编译期引用）。
     */
    static List<Object> activeSpringContexts() {
        Class<?> registryClass = loadClass(SPRING_CONTEXT_REGISTRY);
        if (registryClass == null) {
            return Collections.emptyList();
        }
        try {
            Object result = invokeStaticNoArg(registryClass, "getActiveContexts");
            if (!(result instanceof Iterable<?> iterable)) {
                return Collections.emptyList();
            }
            List<Object> contexts = new ArrayList<>();
            for (Object context : iterable) {
                if (context != null) {
                    contexts.add(context);
                }
            }
            return contexts;
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.debug("[ecosystem] failed to read active Spring contexts: " + cause);
            return Collections.emptyList();
        }
    }
}
