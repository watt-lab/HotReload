package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;

import java.beans.Introspector;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * JDK 内置缓存清理器：类重定义成功后清理以 {@link Class} 为 key 的 JDK 层缓存，
 * 避免「类已经热重载，JDK 仍沿用旧元数据」。
 *
 * <p>清理范围（均带类存在守卫与失败隔离，任何失败只记日志、不向外抛异常）：</p>
 * <ul>
 *   <li>{@link Introspector}：逐类调用公开 API {@link Introspector#flushFromCaches(Class)}，
 *       清理 BeanInfo 与内省信息缓存，无需额外开放模块；</li>
 *   <li>{@code java.io.ObjectStreamClass} 的序列化描述符缓存：JDK 17 中位于内部类
 *       {@code java.io.ObjectStreamClass$Caches} 的静态字段 {@code localDescs} 与
 *       {@code reflectors}（均为 {@code java.io.ClassCache}，内部持有 {@link ClassValue}）。
 *       反射取得两个 {@link ClassValue} 后按重定义类调用 {@link ClassValue#remove(Class)}。
 *       读取 {@code java.io} 私有成员需要 {@code --add-opens java.base/java.io=ALL-UNNAMED}，
 *       未开放时安全降级；</li>
 *   <li>{@link Proxy} 的代理类缓存：JDK 17+ 为 {@code Proxy.proxyCache}
 *       （{@code jdk.internal.loader.ClassLoaderValue}，缓存条目实际存放在各
 *       {@link ClassLoader} 的 ClassLoaderValue map 中），旧版 JDK 为
 *       {@code Proxy.proxyClassCache}（{@code WeakCache}）。JDK 17+ 优先反射调用缓存对象的
 *       {@code removeAll(ClassLoader)}（需开放 {@code java.base/java.lang.reflect} 读取字段
 *       与 {@code java.base/jdk.internal.loader} 调用方法）；否则反射调用
 *       {@code ClassLoader.createOrGetClassLoaderValueMap()} 取得每个类加载器的缓存 map，
 *       移除值为代理类构造器的条目（需 {@code --add-opens java.base/java.lang=ALL-UNNAMED}）。
 *       注意：JDK 17 把 {@code ClassLoader} 的全部字段通过 {@code Reflection.registerFieldsToFilter}
 *       过滤掉了（{@code classLoaderValueMap} 字段反射不可见），因此这里走同包的包级方法而非字段。
 *       上述模块均未开放时安全降级。</li>
 * </ul>
 *
 * <p>重复调用幂等（清缓存操作可重复执行），null/空集合安全；每个类的清理相互隔离，
 * 单类失败不影响同批其它类。</p>
 */
public final class JdkCacheRefresher {

    private static final String LOG_PREFIX = "[jdk-cache] ";

    /** 读取 ObjectStreamClass 内部缓存所需开放项。 */
    private static final String OPEN_IO = "--add-opens java.base/java.io=ALL-UNNAMED";
    /** 读取 Proxy 私有缓存字段所需开放项。 */
    private static final String OPEN_REFLECT = "--add-opens java.base/java.lang.reflect=ALL-UNNAMED";
    /** 反射调用 ClassLoader.createOrGetClassLoaderValueMap 所需开放项（JDK 17+ 推荐路径）。 */
    private static final String OPEN_LANG = "--add-opens java.base/java.lang=ALL-UNNAMED";
    /** 调用 ClassLoaderValue.removeAll / 读取 bootstrap 缓存所需开放项（可选精确路径）。 */
    private static final String OPEN_LOADER = "--add-opens java.base/jdk.internal.loader=ALL-UNNAMED";
    /** Proxy 缓存清理降级时提示的开放项。 */
    private static final String PROXY_OPEN_HINT =
            OPEN_LANG + " (or " + OPEN_REFLECT + " + " + OPEN_LOADER + ")";

    /** 各缓存清理路径的降级日志只记录一次，避免每次重定义刷屏。 */
    private static final AtomicBoolean INTROSPECTOR_DEGRADED_LOGGED = new AtomicBoolean(false);
    private static final AtomicBoolean SERIAL_DEGRADED_LOGGED = new AtomicBoolean(false);
    private static final AtomicBoolean PROXY_DEGRADED_LOGGED = new AtomicBoolean(false);

    private JdkCacheRefresher() {
    }

    /**
     * 对已重定义的类清理 JDK 内置缓存。任何异常都被捕获并降级为日志，不影响调用方主流程。
     *
     * @param redefinedClasses 已成功重定义的类集合，可为 null 或包含 null 元素
     */
    public static void refresh(Collection<Class<?>> redefinedClasses) {
        try {
            refreshInternal(redefinedClasses);
        } catch (Throwable t) {
            HotReloadLog.warn(LOG_PREFIX + "refresh failed: " + t, t);
        }
    }

    private static void refreshInternal(Collection<Class<?>> redefinedClasses) {
        if (redefinedClasses == null || redefinedClasses.isEmpty()) {
            return;
        }
        Set<Class<?>> classes = new LinkedHashSet<>();
        for (Class<?> cls : redefinedClasses) {
            if (cls != null) {
                classes.add(cls);
            }
        }
        if (classes.isEmpty()) {
            return;
        }

        // 每类缓存清理整体隔离：某一步失败不影响其它缓存
        boolean introspectorOk = runIsolated("Introspector", INTROSPECTOR_DEGRADED_LOGGED, null,
                () -> flushIntrospector(classes));
        boolean serialOk = runIsolated("ObjectStreamClass", SERIAL_DEGRADED_LOGGED, OPEN_IO,
                () -> clearObjectStreamCaches(classes));
        boolean proxyOk = runIsolated("Proxy", PROXY_DEGRADED_LOGGED, PROXY_OPEN_HINT,
                () -> clearProxyCaches(classes));

        HotReloadLog.debug(LOG_PREFIX + "cleared JDK caches for " + classes.size() + " class(es)"
                + " (introspector=" + introspectorOk + ", objectStreamClass=" + serialOk
                + ", proxy=" + proxyOk + ")");
    }

    private static boolean runIsolated(String cacheName, AtomicBoolean degradedFlag, String openHint,
                                       BooleanSupplier action) {
        try {
            return action.getAsBoolean();
        } catch (Throwable t) {
            logDegradedOnce(degradedFlag, cacheName, t, openHint);
            return false;
        }
    }

    /**
     * 记录降级日志（每个缓存路径只告警一次），不抛出异常。
     */
    private static void logDegradedOnce(AtomicBoolean flag, String cacheName, Throwable cause,
                                        String openHint) {
        if (!flag.compareAndSet(false, true)) {
            return;
        }
        StringBuilder message = new StringBuilder(160)
                .append(LOG_PREFIX).append(cacheName).append(" cache cleanup degraded");
        if (openHint != null && !openHint.isEmpty()) {
            message.append(" (start JVM with ").append(openHint).append(" to enable)");
        }
        if (cause != null) {
            message.append(": ").append(cause);
        }
        HotReloadLog.warn(message.toString());
    }

    // ------------------------------------------------------------------
    // 1) java.beans.Introspector（公开 API）
    // ------------------------------------------------------------------

    private static boolean flushIntrospector(Set<Class<?>> classes) {
        int cleared = 0;
        for (Class<?> cls : classes) {
            try {
                // 公开 API：清理该类在当前 ThreadGroup 的 BeanInfo 与内省信息缓存
                Introspector.flushFromCaches(cls);
                cleared++;
            } catch (Throwable t) {
                // 单类失败隔离，不影响同批其它类
                logDegradedOnce(INTROSPECTOR_DEGRADED_LOGGED, "Introspector", t, null);
            }
        }
        return cleared > 0;
    }

    // ------------------------------------------------------------------
    // 2) java.io.ObjectStreamClass 序列化描述符缓存
    // ------------------------------------------------------------------

    private static boolean clearObjectStreamCaches(Set<Class<?>> classes) {
        ClassValue<?> localDescs = SerialCacheHolder.LOCAL_DESCS;
        ClassValue<?> reflectors = SerialCacheHolder.REFLECTORS;
        if (localDescs == null && reflectors == null) {
            // 当前 JDK 无该内部结构或无权访问（已由 Holder 记日志）
            return false;
        }
        int cleared = 0;
        for (Class<?> cls : classes) {
            try {
                if (localDescs != null) {
                    localDescs.remove(cls);
                }
                if (reflectors != null) {
                    reflectors.remove(cls);
                }
                cleared++;
            } catch (Throwable t) {
                // 单类失败隔离
                logDegradedOnce(SERIAL_DEGRADED_LOGGED, "ObjectStreamClass", t, OPEN_IO);
            }
        }
        return cleared > 0;
    }

    /**
     * 解析 {@code java.io.ObjectStreamClass$Caches} 中两个 {@code ClassCache} 内部的
     * {@link ClassValue}；字段/类缺失或无权访问时返回 null（只记录一次日志）。
     */
    private static final class SerialCacheHolder {

        static final ClassValue<?> LOCAL_DESCS = resolve("localDescs");
        static final ClassValue<?> REFLECTORS = resolve("reflectors");

        private SerialCacheHolder() {
        }

        private static ClassValue<?> resolve(String fieldName) {
            Class<?> cachesClass;
            try {
                cachesClass = Class.forName("java.io.ObjectStreamClass$Caches", false, null);
            } catch (ClassNotFoundException e) {
                HotReloadLog.debug(LOG_PREFIX + "ObjectStreamClass$Caches not present on this JDK; skipped");
                return null;
            } catch (Throwable t) {
                logDegradedOnce(SERIAL_DEGRADED_LOGGED, "ObjectStreamClass", t, OPEN_IO);
                return null;
            }
            try {
                Field cacheField;
                try {
                    cacheField = cachesClass.getDeclaredField(fieldName);
                } catch (NoSuchFieldException e) {
                    HotReloadLog.debug(LOG_PREFIX + "ObjectStreamClass$Caches." + fieldName
                            + " not present on this JDK; skipped");
                    return null;
                }
                if (!Modifier.isStatic(cacheField.getModifiers())) {
                    return null;
                }
                // 需要 --add-opens java.base/java.io=ALL-UNNAMED
                cacheField.setAccessible(true);
                Object classCache = cacheField.get(null);
                if (classCache == null) {
                    return null;
                }
                Field mapField = findField(classCache.getClass(), "map");
                if (mapField == null || !ClassValue.class.isAssignableFrom(mapField.getType())) {
                    HotReloadLog.debug(LOG_PREFIX + "ObjectStreamClass$Caches." + fieldName
                            + " has no ClassValue map on this JDK; skipped");
                    return null;
                }
                mapField.setAccessible(true);
                Object map = mapField.get(classCache);
                return map instanceof ClassValue<?> classValue ? classValue : null;
            } catch (Throwable t) {
                logDegradedOnce(SERIAL_DEGRADED_LOGGED, "ObjectStreamClass", t, OPEN_IO);
                return null;
            }
        }
    }

    // ------------------------------------------------------------------
    // 3) java.lang.reflect.Proxy 代理类缓存
    // ------------------------------------------------------------------

    private static boolean clearProxyCaches(Set<Class<?>> classes) {
        // 需要失效的 ClassLoader：重定义类所在的加载器（null 表示 bootstrap 加载器）
        Set<ClassLoader> loaders = new LinkedHashSet<>();
        boolean bootstrap = false;
        for (Class<?> cls : classes) {
            try {
                ClassLoader loader = cls.getClassLoader();
                if (loader == null) {
                    bootstrap = true;
                } else {
                    loaders.add(loader);
                }
            } catch (Throwable t) {
                HotReloadLog.debug(LOG_PREFIX + "cannot resolve class loader for " + cls.getName()
                        + ": " + t);
            }
        }
        if (loaders.isEmpty() && !bootstrap) {
            return false;
        }

        Object cache = null;
        Field cacheField = ProxyCacheFieldHolder.FIELD;
        if (cacheField != null) {
            try {
                cache = cacheField.get(null);
            } catch (Throwable t) {
                HotReloadLog.debug(LOG_PREFIX + "cannot read Proxy cache field: " + t);
            }
        }

        boolean handled;
        if (cache != null && isClassLoaderValueCache(cache)) {
            handled = clearClassLoaderValueProxyCache(cache, loaders, bootstrap);
        } else if (cache != null) {
            handled = clearLegacyProxyCache(cache, loaders);
        } else if (ProxyCacheFieldHolder.USES_CLASS_LOADER_VALUE) {
            // JDK 17+：即使 Proxy.proxyCache 字段无权读取（未开放 java.lang.reflect），
            // 仍可通过 ClassLoader.createOrGetClassLoaderValueMap() 清理缓存 map
            // （需要 --add-opens java.base/java.lang=ALL-UNNAMED）
            handled = clearLoaderValueMapProxyEntries(loaders, bootstrap);
        } else {
            handled = false;
        }
        if (!handled && !loaders.isEmpty()) {
            // 仅当存在非 bootstrap 加载器的类需要清理却无法清理时告警；
            // bootstrap 加载器代理缓存清理依赖可选的 jdk.internal.loader 开放项，仅记 debug
            logDegradedOnce(PROXY_DEGRADED_LOGGED, "Proxy", null, PROXY_OPEN_HINT);
        }
        return handled;
    }

    /**
     * JDK 17+：{@code Proxy.proxyCache} 是 {@code jdk.internal.loader.ClassLoaderValue}，
     * 缓存条目实际存放在各 {@link ClassLoader} 的 ClassLoaderValue map 中。
     */
    private static boolean clearClassLoaderValueProxyCache(Object cache, Set<ClassLoader> loaders,
                                                           boolean bootstrap) {
        // 路径 A：精确调用 ClassLoaderValue.removeAll(ClassLoader)
        // （需要 java.base/java.lang.reflect 读取字段 + java.base/jdk.internal.loader 调用方法；
        //   null 表示 bootstrap 加载器）
        Method removeAll = ProxyRemoveAllHolder.REMOVE_ALL;
        if (removeAll != null) {
            boolean allOk = true;
            if (bootstrap) {
                allOk = invokeRemoveAll(removeAll, cache, null);
            }
            for (ClassLoader loader : loaders) {
                allOk &= invokeRemoveAll(removeAll, cache, loader);
            }
            if (allOk) {
                return true;
            }
        }
        // 路径 B：从各 ClassLoader 的 ClassLoaderValue map 移除代理类构造器条目
        // （需要 --add-opens java.base/java.lang=ALL-UNNAMED）
        return clearLoaderValueMapProxyEntries(loaders, bootstrap);
    }

    /**
     * 从各 {@link ClassLoader} 的 ClassLoaderValue map 中移除代理类构造器对应的缓存条目。
     */
    private static boolean clearLoaderValueMapProxyEntries(Set<ClassLoader> loaders, boolean bootstrap) {
        boolean available = false;
        for (ClassLoader loader : loaders) {
            try {
                Object map = ClassLoaderValueMapHolder.getLoaderValueMap(loader);
                if (map != null) {
                    available = true;
                    removeProxyEntries(map);
                }
            } catch (Throwable t) {
                HotReloadLog.debug(LOG_PREFIX + "cannot clean Proxy cache for ClassLoader " + loader
                        + ": " + t);
            }
        }
        if (bootstrap) {
            Field bootMapField = ClassLoaderValueMapHolder.BOOT_FIELD;
            if (bootMapField != null) {
                try {
                    Object map = bootMapField.get(null);
                    if (map != null) {
                        available = true;
                        removeProxyEntries(map);
                    }
                } catch (Throwable t) {
                    HotReloadLog.debug(LOG_PREFIX + "cannot clear bootstrap Proxy cache: " + t);
                }
            } else {
                HotReloadLog.debug(LOG_PREFIX + "bootstrap Proxy cache not cleared (requires "
                        + OPEN_LOADER + ")");
            }
        }
        return available;
    }

    /**
     * 旧版 JDK（{@code proxyClassCache} 为 {@code WeakCache}）：尝试 removeAll / 清空内部 map。
     */
    private static boolean clearLegacyProxyCache(Object cache, Set<ClassLoader> loaders) {
        Method removeAllLoader = ProxyRemoveAllHolder.REMOVE_ALL;
        if (removeAllLoader != null) {
            boolean allOk = true;
            for (ClassLoader loader : loaders) {
                allOk &= invokeRemoveAll(removeAllLoader, cache, loader);
            }
            if (allOk) {
                return true;
            }
        }
        Method removeAll = findAccessibleMethod(cache.getClass(), "removeAll");
        if (removeAll != null) {
            try {
                removeAll.invoke(cache);
                return true;
            } catch (Throwable t) {
                HotReloadLog.debug(LOG_PREFIX + "Proxy cache removeAll() failed: " + t);
            }
        }
        Field mapField = findField(cache.getClass(), "map");
        if (mapField != null) {
            try {
                mapField.setAccessible(true);
                Object map = mapField.get(cache);
                if (map instanceof Map<?, ?> legacyMap) {
                    legacyMap.clear();
                    return true;
                }
            } catch (Throwable t) {
                HotReloadLog.debug(LOG_PREFIX + "cannot clear legacy Proxy cache map: " + t);
            }
        }
        logDegradedOnce(PROXY_DEGRADED_LOGGED, "Proxy", null, PROXY_OPEN_HINT);
        return false;
    }

    private static boolean isClassLoaderValueCache(Object cache) {
        return cache.getClass().getName().startsWith("jdk.internal.loader.");
    }

    private static boolean invokeRemoveAll(Method removeAll, Object cache, ClassLoader loader) {
        try {
            removeAll.invoke(cache, loader);
            return true;
        } catch (Throwable t) {
            HotReloadLog.debug(LOG_PREFIX + "Proxy cache removeAll(" + loader + ") failed: " + t);
            return false;
        }
    }

    /**
     * 从 {@link ClassLoader} 的 ClassLoaderValue 缓存 map 中移除代理类构造器（值）对应的条目。
     */
    private static int removeProxyEntries(Object rawMap) {
        if (!(rawMap instanceof Map<?, ?>)) {
            return 0;
        }
        @SuppressWarnings("unchecked")
        Map<Object, Object> map = (Map<Object, Object>) rawMap;
        int removed = 0;
        try {
            for (Map.Entry<Object, Object> entry : map.entrySet()) {
                Object value = entry.getValue();
                if (isProxyConstructor(value) && map.remove(entry.getKey(), value)) {
                    removed++;
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug(LOG_PREFIX + "Proxy cache entry scan failed: " + t);
        }
        return removed;
    }

    private static boolean isProxyConstructor(Object value) {
        if (!(value instanceof Constructor<?> constructor)) {
            return false;
        }
        try {
            return Proxy.isProxyClass(constructor.getDeclaringClass());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 解析 {@link Proxy} 的静态代理缓存字段：JDK 17+ 为 {@code proxyCache}，
     * 旧版 JDK 为 {@code proxyClassCache}。字段名通过不带 setAccessible 的
     * {@code getDeclaredField} 探测（无需开放模块即可判断，用于选择清理策略）；
     * 真正读取字段需要 {@code --add-opens java.base/java.lang.reflect=ALL-UNNAMED}。
     */
    private static final class ProxyCacheFieldHolder {

        static final String FIELD_NAME = resolveFieldName();
        /** 为 true 表示 JDK 17+ 的 ClassLoaderValue 形式（proxyCache），可走 ClassLoader map 路径。 */
        static final boolean USES_CLASS_LOADER_VALUE = "proxyCache".equals(FIELD_NAME);
        static final Field FIELD = resolveAccessibleField(FIELD_NAME);

        private ProxyCacheFieldHolder() {
        }

        private static String resolveFieldName() {
            for (String candidate : new String[]{"proxyClassCache", "proxyCache"}) {
                try {
                    Field field = Proxy.class.getDeclaredField(candidate);
                    if (Modifier.isStatic(field.getModifiers())) {
                        return candidate;
                    }
                } catch (NoSuchFieldException ignored) {
                    // 尝试下一个版本的字段名
                } catch (Throwable t) {
                    HotReloadLog.debug(LOG_PREFIX + "cannot inspect java.lang.reflect.Proxy." + candidate
                            + ": " + t);
                }
            }
            HotReloadLog.debug(LOG_PREFIX + "java.lang.reflect.Proxy has no known proxy cache field"
                    + " on this JDK; skipped");
            return null;
        }

        private static Field resolveAccessibleField(String fieldName) {
            if (fieldName == null) {
                return null;
            }
            try {
                Field field = Proxy.class.getDeclaredField(fieldName);
                // 需要 --add-opens java.base/java.lang.reflect=ALL-UNNAMED
                field.setAccessible(true);
                return field;
            } catch (Throwable t) {
                // 模块未开放：记录 debug，由更高优先级的 ClassLoader map 路径继续尝试
                HotReloadLog.debug(LOG_PREFIX + "Proxy." + fieldName + " not accessible ("
                        + OPEN_REFLECT + "): " + t);
                return null;
            }
        }
    }

    /**
     * 解析缓存对象的 {@code removeAll(ClassLoader)}：
     * JDK 17+ 的 {@code ClassLoaderValue} 需开放 {@code jdk.internal.loader}；
     * 未开放时返回 null 走 ClassLoader map 后备路径。
     */
    private static final class ProxyRemoveAllHolder {

        static final Method REMOVE_ALL = resolve();

        private ProxyRemoveAllHolder() {
        }

        private static Method resolve() {
            Field cacheField = ProxyCacheFieldHolder.FIELD;
            if (cacheField == null) {
                return null;
            }
            try {
                Method method = cacheField.getType().getMethod("removeAll", ClassLoader.class);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException e) {
                return null;
            } catch (Throwable t) {
                HotReloadLog.debug(LOG_PREFIX + "Proxy cache removeAll(ClassLoader) not accessible ("
                        + OPEN_LOADER + "): " + t);
                return null;
            }
        }
    }

    /**
     * 解析每个 {@link ClassLoader} 的 ClassLoaderValue map。
     *
     * <p>注意：JDK 17 通过 {@code Reflection.registerFieldsToFilter(ClassLoader.class, "*")}
     * 过滤了 {@code ClassLoader} 的全部字段，{@code classLoaderValueMap} 字段反射不可见；
     * 同包的包级方法 {@code createOrGetClassLoaderValueMap()} 不受方法过滤影响，
     * 开放 {@code java.base/java.lang} 后即可调用。字段仅作为老版本 JDK 的后备。</p>
     */
    private static final class ClassLoaderValueMapHolder {

        static final Method METHOD = resolveMethod();
        static final Field FIELD = METHOD == null ? resolveField() : null;
        static final Field BOOT_FIELD = resolveBootLoaderField();

        private ClassLoaderValueMapHolder() {
        }

        static Object getLoaderValueMap(ClassLoader loader) throws Exception {
            if (METHOD != null) {
                return METHOD.invoke(loader);
            }
            if (FIELD != null) {
                return FIELD.get(loader);
            }
            return null;
        }

        private static Method resolveMethod() {
            try {
                Method method = ClassLoader.class.getDeclaredMethod("createOrGetClassLoaderValueMap");
                if (!Map.class.isAssignableFrom(method.getReturnType())) {
                    return null;
                }
                // 需要 --add-opens java.base/java.lang=ALL-UNNAMED
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException e) {
                HotReloadLog.debug(LOG_PREFIX + "ClassLoader.createOrGetClassLoaderValueMap not present"
                        + " on this JDK; skipped");
                return null;
            } catch (Throwable t) {
                HotReloadLog.debug(LOG_PREFIX + "ClassLoader.createOrGetClassLoaderValueMap not accessible ("
                        + OPEN_LANG + "): " + t);
                return null;
            }
        }

        private static Field resolveField() {
            try {
                Field field = ClassLoader.class.getDeclaredField("classLoaderValueMap");
                field.setAccessible(true);
                return field;
            } catch (Throwable t) {
                // JDK 17 该字段被反射过滤（NoSuchFieldException），仅老版本 JDK 可能可用
                HotReloadLog.debug(LOG_PREFIX + "ClassLoader.classLoaderValueMap not accessible ("
                        + OPEN_LANG + "): " + t);
                return null;
            }
        }

        private static Field resolveBootLoaderField() {
            try {
                Class<?> bootLoader = Class.forName("jdk.internal.loader.BootLoader", false, null);
                for (String name : new String[]{"CLASS_LOADER_VALUE_MAP", "classLoaderValueMap"}) {
                    try {
                        Field field = bootLoader.getDeclaredField(name);
                        if (!Modifier.isStatic(field.getModifiers())) {
                            continue;
                        }
                        // 需要 --add-opens java.base/jdk.internal.loader=ALL-UNNAMED
                        field.setAccessible(true);
                        return field;
                    } catch (NoSuchFieldException ignored) {
                        // 尝试下一候选字段名
                    }
                }
                return null;
            } catch (Throwable t) {
                HotReloadLog.debug(LOG_PREFIX + "bootstrap Proxy cache not accessible (" + OPEN_LOADER
                        + "): " + t);
                return null;
            }
        }
    }

    // ------------------------------------------------------------------
    // 反射辅助
    // ------------------------------------------------------------------

    private static Field findField(Class<?> start, String name) {
        for (Class<?> type = start; type != null && type != Object.class; type = type.getSuperclass()) {
            try {
                return type.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // 继续向父类查找
            }
        }
        return null;
    }

    private static Method findAccessibleMethod(Class<?> type, String name, Class<?>... parameterTypes) {
        try {
            Method method = type.getMethod(name, parameterTypes);
            method.setAccessible(true);
            return method;
        } catch (Throwable t) {
            return null;
        }
    }
}
