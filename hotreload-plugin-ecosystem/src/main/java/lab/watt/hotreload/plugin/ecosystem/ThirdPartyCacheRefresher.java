package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.core.HotReloadLog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 第三方库元数据缓存清理器：类重定义后清理按 Class 缓存一次的序列化/反序列化/Bean 元数据，
 * 使 DTO/实体字段或注解变更立即反映到 JSON 读写、Bean 拷贝与 Excel 导出中。
 *
 * <p>覆盖目标（全部使用类存在守卫 + declared field 反射，缺失库或字段版本不匹配时安全跳过）：</p>
 * <ul>
 *     <li><b>Jackson 2.x</b>（以及存在时的 Jackson 3 {@code tools.jackson}）：跟踪的 ObjectMapper 实例
 *     （{@code _rootDeserializers}、{@code _typeFactory._typeCache}、Jackson 2 的
 *     {@code _serializerProvider._serializerCache} / {@code _deserializationContext._cache}，
 *     Jackson 3 的 {@code _serializationContexts} / {@code _deserializationContexts} flush 方法）
 *     + 全局默认 {@code TypeFactory} 缓存</li>
 *     <li><b>Fastjson2</b>：{@code JSONFactory} 默认 {@code ObjectReaderProvider}/
 *     {@code ObjectWriterProvider} 的 {@code clear()}（不可用时回退清缓存字段）+ 静态 last-reader 缓存</li>
 *     <li><b>Gson</b>：构造钩子跟踪的存活 Gson 实例的 {@code typeTokenCache}</li>
 *     <li><b>HuTool</b>：{@code BeanDescCache.INSTANCE.clear()} / {@code BeanInfoCache.INSTANCE.clear()}
 *     （不清 ConverterRegistry 以免丢失用户自定义转换器）</li>
 *     <li><b>EasyExcel</b>：{@code ClassUtils} 的 {@code FIELD_CACHE}/{@code CLASS_CONTENT_CACHE}/
 *     {@code CONTENT_CACHE} + {@code removeThreadLocalCache()}</li>
 *     <li><b>MapStruct</b>：{@code Mappers} 无运行时静态缓存（生成实现类为编译期产物），守卫安全跳过；
 *     生成实现类变更由类重定义覆盖，无需清理缓存</li>
 * </ul>
 *
 * <p>每个库独立 try/catch 隔离；单项失败不影响其它库与主流程。</p>
 */
final class ThirdPartyCacheRefresher {

    private static final String JACKSON_MAPPER = "com.fasterxml.jackson.databind.ObjectMapper";
    private static final String JACKSON_TYPE_FACTORY = "com.fasterxml.jackson.databind.type.TypeFactory";
    private static final String JACKSON3_MAPPER = "tools.jackson.databind.ObjectMapper";
    private static final String JACKSON3_TYPE_FACTORY = "tools.jackson.databind.type.TypeFactory";
    private static final String FASTJSON2_FACTORY = "com.alibaba.fastjson2.JSONFactory";
    private static final String FASTJSON2_READER_PROVIDER = "com.alibaba.fastjson2.reader.ObjectReaderProvider";
    private static final String GSON = "com.google.gson.Gson";
    private static final String HUTOOL_BEAN_DESC_CACHE = "cn.hutool.core.bean.BeanDescCache";
    private static final String HUTOOL_BEAN_INFO_CACHE = "cn.hutool.core.bean.BeanInfoCache";
    private static final String EASYEXCEL_CLASS_UTILS = "com.alibaba.excel.util.ClassUtils";
    private static final String MAPSTRUCT_MAPPERS = "org.mapstruct.factory.Mappers";

    private static final String[] FASTJSON2_CACHE_FIELDS = {
            "cache", "cacheFieldBased", "cacheFieldNamesSorted", "cacheFieldNamesSortedFieldBased",
            "hashCache", "tclHashCaches"
    };
    private static final String[] EASYEXCEL_CACHE_FIELDS = {
            "FIELD_CACHE", "CLASS_CONTENT_CACHE", "CONTENT_CACHE"
    };

    private ThirdPartyCacheRefresher() {
    }

    /**
     * 类重定义后清理全部可用第三方库的缓存。空输入直接返回以省开销。
     */
    static void refreshForClasses(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        try {
            clearJackson();
        } catch (Throwable t) {
            HotReloadLog.debug("[ecosystem] Jackson cache cleanup skipped: " + t);
        }
        try {
            clearFastjson2();
        } catch (Throwable t) {
            HotReloadLog.debug("[ecosystem] Fastjson2 cache cleanup skipped: " + t);
        }
        try {
            clearGson();
        } catch (Throwable t) {
            HotReloadLog.debug("[ecosystem] Gson cache cleanup skipped: " + t);
        }
        try {
            clearHutool();
        } catch (Throwable t) {
            HotReloadLog.debug("[ecosystem] HuTool cache cleanup skipped: " + t);
        }
        try {
            clearEasyExcel();
        } catch (Throwable t) {
            HotReloadLog.debug("[ecosystem] EasyExcel cache cleanup skipped: " + t);
        }
        try {
            clearMapStruct();
        } catch (Throwable t) {
            HotReloadLog.debug("[ecosystem] MapStruct cleanup skipped: " + t);
        }
    }

    // ------------------------------------------------------------------
    // Jackson 2.x
    // ------------------------------------------------------------------

    private static void clearJackson() {
        boolean jackson2Present = loadClass(JACKSON_MAPPER) != null;
        boolean jackson3Present = loadClass(JACKSON3_MAPPER) != null;
        if (!jackson2Present && !jackson3Present) {
            HotReloadLog.debug("[ecosystem] Jackson is not on the classpath, cache cleanup skipped");
            return;
        }
        boolean cleared = false;
        for (Object mapper : InstanceTracker.objectMappers()) {
            try {
                cleared |= clearJacksonMapper(mapper);
            } catch (Throwable t) {
                HotReloadLog.debug("[ecosystem] Jackson cache cleanup skipped for mapper instance: " + t);
            }
        }
        cleared |= clearJacksonDefaultTypeFactory(JACKSON_TYPE_FACTORY);
        cleared |= clearJacksonDefaultTypeFactory(JACKSON3_TYPE_FACTORY);
        if (cleared) {
            HotReloadLog.debug("[ecosystem] cleared Jackson caches");
        }
    }

    private static boolean clearJacksonMapper(Object mapper) {
        boolean cleared = false;
        cleared |= clearMapField(mapper, "_rootDeserializers");

        Object typeFactory = readField(mapper, "_typeFactory");
        cleared |= clearCacheField(typeFactory, "_typeCache");

        // Jackson 3（tools.jackson）字段名与 flush 入口与 Jackson 2 不同：
        // _serializationContexts / _deserializationContexts 上直接暴露 flushCachedSerializers / flushCachedDeserializers
        boolean jackson3 = hasDeclaredField(mapper.getClass(), "_serializationContexts");
        if (jackson3) {
            Object serializationContexts = readField(mapper, "_serializationContexts");
            if (serializationContexts != null) {
                cleared |= invokeNoArg(serializationContexts, "flushCachedSerializers");
            }
            Object deserializationContexts = readField(mapper, "_deserializationContexts");
            if (deserializationContexts != null) {
                cleared |= invokeNoArg(deserializationContexts, "flushCachedDeserializers");
            }
        } else {
            Object serializerProvider = readField(mapper, "_serializerProvider");
            Object serializerCache = readField(serializerProvider, "_serializerCache");
            if (serializerCache != null) {
                cleared |= invokeNoArg(serializerCache, "flush");
                cleared |= clearCacheField(serializerCache, "_sharedMap");
            }

            Object deserializationContext = readField(mapper, "_deserializationContext");
            Object deserializerCache = readField(deserializationContext, "_cache");
            if (deserializerCache != null) {
                cleared |= invokeNoArg(deserializerCache, "flushCachedDeserializers");
                cleared |= clearCacheField(deserializerCache, "_cachedDeserializers");
                cleared |= clearMapField(deserializerCache, "_incompleteDeserializers");
            }
        }
        return cleared;
    }

    private static boolean clearJacksonDefaultTypeFactory(String typeFactoryClassName) {
        try {
            Class<?> typeFactoryClass = loadClass(typeFactoryClassName);
            if (typeFactoryClass == null) {
                return false;
            }
            Object factory = invokeStaticObject(typeFactoryClass, "defaultInstance");
            if (factory == null) {
                factory = readStaticField(typeFactoryClass, "instance");
            }
            if (factory == null) {
                // Jackson 3（tools.jackson）默认实例工厂方法为 createDefaultInstance()
                factory = invokeStaticObject(typeFactoryClass, "createDefaultInstance");
            }
            return clearCacheField(factory, "_typeCache");
        } catch (Throwable t) {
            HotReloadLog.debug("[ecosystem] Jackson default TypeFactory cache cleanup skipped: "
                    + typeFactoryClassName + ": " + t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Fastjson2
    // ------------------------------------------------------------------

    private static void clearFastjson2() {
        Class<?> factoryClass = loadClass(FASTJSON2_FACTORY);
        if (factoryClass == null) {
            HotReloadLog.debug("[ecosystem] Fastjson2 is not on the classpath, cache cleanup skipped");
            return;
        }
        boolean cleared = false;
        Object readerProvider = invokeStaticObject(factoryClass, "getDefaultObjectReaderProvider");
        if (readerProvider == null) {
            readerProvider = readStaticField(factoryClass, "defaultObjectReaderProvider");
        }
        cleared |= clearFastjsonProvider(readerProvider);
        Object writerProvider = invokeStaticObject(factoryClass, "getDefaultObjectWriterProvider");
        if (writerProvider == null) {
            writerProvider = readStaticField(factoryClass, "defaultObjectWriterProvider");
        }
        cleared |= clearFastjsonProvider(writerProvider);
        cleared |= clearFastjsonLastReaderCache();
        if (cleared) {
            HotReloadLog.debug("[ecosystem] cleared Fastjson2 default provider caches");
        }
    }

    private static boolean clearFastjsonProvider(Object provider) {
        if (provider == null) {
            return false;
        }
        if (invokeNoArg(provider, "clear")) {
            return true;
        }
        boolean cleared = false;
        for (String fieldName : FASTJSON2_CACHE_FIELDS) {
            cleared |= clearMapField(provider, fieldName);
        }
        return cleared;
    }

    private static boolean clearFastjsonLastReaderCache() {
        try {
            Class<?> readerProviderClass = loadClass(FASTJSON2_READER_PROVIDER);
            if (readerProviderClass == null) {
                return false;
            }
            Field field = findField(readerProviderClass, "readerCache");
            if (field == null || Modifier.isFinal(field.getModifiers())) {
                return false;
            }
            field.setAccessible(true);
            if (field.get(null) == null) {
                return false;
            }
            field.set(null, null);
            return true;
        } catch (Throwable t) {
            HotReloadLog.debug("[ecosystem] Fastjson2 readerCache cleanup skipped: " + t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Gson
    // ------------------------------------------------------------------

    private static void clearGson() {
        if (loadClass(GSON) == null) {
            HotReloadLog.debug("[ecosystem] Gson is not on the classpath, cache cleanup skipped");
            return;
        }
        List<Object> gsons = InstanceTracker.gsons();
        if (gsons.isEmpty()) {
            HotReloadLog.debug("[ecosystem] no live Gson instances tracked, cache cleanup skipped");
            return;
        }
        boolean cleared = false;
        for (Object gson : gsons) {
            try {
                cleared |= clearMapField(gson, "typeTokenCache");
            } catch (Throwable t) {
                HotReloadLog.debug("[ecosystem] Gson cache cleanup skipped for instance: " + t);
            }
        }
        if (cleared) {
            HotReloadLog.debug("[ecosystem] cleared Gson typeTokenCache for tracked instances");
        }
    }

    // ------------------------------------------------------------------
    // HuTool
    // ------------------------------------------------------------------

    private static void clearHutool() {
        Class<?> beanDescCache = loadClass(HUTOOL_BEAN_DESC_CACHE);
        Class<?> beanInfoCache = loadClass(HUTOOL_BEAN_INFO_CACHE);
        if (beanDescCache == null && beanInfoCache == null) {
            HotReloadLog.debug("[ecosystem] HuTool is not on the classpath, cache cleanup skipped");
            return;
        }
        if (clearHutoolSingleton(HUTOOL_BEAN_DESC_CACHE)) {
            HotReloadLog.debug("[ecosystem] cleared HuTool BeanDescCache");
        }
        if (clearHutoolSingleton(HUTOOL_BEAN_INFO_CACHE)) {
            HotReloadLog.debug("[ecosystem] cleared HuTool BeanInfoCache");
        }
    }

    private static boolean clearHutoolSingleton(String className) {
        Class<?> cacheClass = loadClass(className);
        if (cacheClass == null) {
            return false;
        }
        try {
            Object instance = readStaticField(cacheClass, "INSTANCE");
            return invokeNoArg(instance, "clear");
        } catch (Throwable t) {
            HotReloadLog.debug("[ecosystem] HuTool cache cleanup skipped for " + className + ": " + t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // EasyExcel
    // ------------------------------------------------------------------

    private static void clearEasyExcel() {
        Class<?> classUtils = loadClass(EASYEXCEL_CLASS_UTILS);
        if (classUtils == null) {
            HotReloadLog.debug("[ecosystem] EasyExcel is not on the classpath, cache cleanup skipped");
            return;
        }
        boolean cleared = false;
        for (String fieldName : EASYEXCEL_CACHE_FIELDS) {
            try {
                Object cache = readStaticField(classUtils, fieldName);
                if (cache instanceof Map<?, ?> map) {
                    map.clear();
                    cleared = true;
                } else if (cache != null) {
                    cleared |= clearCacheObject(cache);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[ecosystem] EasyExcel cache field " + fieldName + " cleanup skipped: " + t);
            }
        }
        cleared |= invokeStaticNoArgVoid(classUtils, "removeThreadLocalCache");
        if (cleared) {
            HotReloadLog.debug("[ecosystem] cleared EasyExcel ClassUtils caches");
        }
    }

    // ------------------------------------------------------------------
    // MapStruct
    // ------------------------------------------------------------------

    /**
     * MapStruct 无运行时静态缓存：{@code Mappers} 通过 ServiceLoader 发现编译期生成的实现类，
     * 实现类为普通类，字段/方法变更由类重定义覆盖。这里仅做类存在守卫，确认加载不破坏 MapStruct；
     * 若未来版本暴露静态生成映射缓存，则在此 best-effort 清理。
     */
    private static void clearMapStruct() {
        Class<?> mappersClass = loadClass(MAPSTRUCT_MAPPERS);
        if (mappersClass == null) {
            HotReloadLog.debug("[ecosystem] MapStruct is not on the classpath, cleanup skipped");
            return;
        }
        // 1.6.x 无静态生成映射缓存；防御性清理任意静态 Map 字段（未来版本兼容）
        boolean cleared = false;
        for (Class<?> current = mappersClass; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                try {
                    if (!Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(null);
                    if (value instanceof Map<?, ?> map) {
                        map.clear();
                        cleared = true;
                    }
                } catch (Throwable ignored) {
                    // 单个静态字段不可读时跳过
                }
            }
        }
        if (cleared) {
            HotReloadLog.debug("[ecosystem] cleared MapStruct static mapper cache");
        }
    }

    // ------------------------------------------------------------------
    // 反射辅助
    // ------------------------------------------------------------------

    private static Class<?> loadClass(String name) {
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
        ClassLoader own = ThirdPartyCacheRefresher.class.getClassLoader();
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

    private static Field findField(Class<?> type, String name) {
        if (type == null) {
            return null;
        }
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                // continue up the hierarchy
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * 判断类型（含父类）是否声明指定字段，用于区分 Jackson 2 / Jackson 3 的字段命名差异。
     */
    private static boolean hasDeclaredField(Class<?> type, String name) {
        return findField(type, name) != null;
    }

    private static Object readField(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            Field field = findField(target.getClass(), name);
            return field == null ? null : field.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object readStaticField(Class<?> type, String name) {
        if (type == null) {
            return null;
        }
        try {
            Field field = findField(type, name);
            return field == null ? null : field.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean clearMapField(Object target, String name) {
        if (target == null) {
            return false;
        }
        try {
            Field field = findField(target.getClass(), name);
            if (field == null) {
                return false;
            }
            Object value = field.get(target);
            if (value instanceof Map<?, ?> map) {
                map.clear();
                return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean clearCacheField(Object target, String name) {
        if (target == null) {
            return false;
        }
        try {
            Field field = findField(target.getClass(), name);
            if (field == null) {
                return false;
            }
            return clearCacheObject(field.get(target));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 清理一个缓存对象：Map 直接 clear；否则尝试无参 clear()；再否则清理其内部 Map 字段。
     */
    private static boolean clearCacheObject(Object cache) {
        if (cache == null) {
            return false;
        }
        if (cache instanceof Map<?, ?> map) {
            try {
                map.clear();
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
        if (invokeNoArg(cache, "clear")) {
            return true;
        }
        boolean cleared = false;
        for (Class<?> current = cache.getClass(); current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                try {
                    if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(cache);
                    if (value instanceof Map<?, ?> map) {
                        map.clear();
                        cleared = true;
                    }
                } catch (Throwable ignored) {
                    // 单个字段失败不影响其余字段
                }
            }
        }
        return cleared;
    }

    private static Method findNoArgMethod(Class<?> type, String name) {
        if (type == null) {
            return null;
        }
        try {
            Method method = type.getMethod(name);
            if (method.getParameterCount() == 0) {
                return method;
            }
        } catch (Throwable ignored) {
            // fall through to declared methods
        }
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name);
                if (method.getParameterCount() == 0) {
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

    private static boolean invokeNoArg(Object target, String methodName) {
        if (target == null) {
            return false;
        }
        try {
            Method method = findNoArgMethod(target.getClass(), methodName);
            if (method == null) {
                return false;
            }
            try {
                method.setAccessible(true);
            } catch (Throwable ignored) {
                // public method may still be invokable
            }
            method.invoke(target);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object invokeStaticObject(Class<?> type, String methodName) {
        if (type == null) {
            return null;
        }
        try {
            Method method = findNoArgMethod(type, methodName);
            if (method == null) {
                return null;
            }
            try {
                method.setAccessible(true);
            } catch (Throwable ignored) {
                // ignore
            }
            return method.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean invokeStaticNoArgVoid(Class<?> type, String methodName) {
        if (type == null) {
            return false;
        }
        try {
            Method method = findNoArgMethod(type, methodName);
            if (method == null) {
                return false;
            }
            try {
                method.setAccessible(true);
            } catch (Throwable ignored) {
                // ignore
            }
            method.invoke(null);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
