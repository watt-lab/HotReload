package lab.watt.hotreload.plugin.mybatisplus;

import lab.watt.hotreload.core.HotReloadLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.binding.MapperRegistry;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.builder.annotation.MapperAnnotationBuilder;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.type.TypeHandler;
import org.apache.ibatis.type.TypeHandlerRegistry;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 类重定义驱动的 MyBatis / MyBatis-Plus 热重载：
 * <ul>
 *     <li>Mapper 接口改动：重建注解 SQL 与 BaseMapper CRUD 语句（含 XML 的 Mapper 交给 XML 重载器）</li>
 *     <li>实体字段改动：重建 MP TableInfo，并同步引用该实体的 BaseMapper CRUD 列</li>
 *     <li>typeHandler / Interceptor：Configuration 级注册热更新（Interceptor 实例随类热替换自动生效）</li>
 * </ul>
 *
 * <p>MyBatis-Plus 相关类通过反射调用，插件本身不硬依赖 MP，纯 MyBatis 环境同样可用。</p>
 */
final class MyBatisMapperReloader {

    private static final boolean MP_PRESENT = detectMybatisPlus();

    private static final Set<String> ENTITY_ANNOTATIONS = Set.of(
            "com.baomidou.mybatisplus.annotation.TableName",
            "com.baomidou.mybatisplus.annotation.TableId",
            "com.baomidou.mybatisplus.annotation.TableField",
            "com.baomidou.mybatisplus.annotation.TableLogic");

    private MyBatisMapperReloader() {
    }

    static void handle(List<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        Set<Class<?>> mappers = new LinkedHashSet<>();
        Set<Class<?>> entities = new LinkedHashSet<>();
        List<Class<?>> typeHandlers = new ArrayList<>();
        List<Class<?>> interceptors = new ArrayList<>();
        for (Class<?> cls : classes) {
            if (cls == null) {
                continue;
            }
            try {
                if (isMapperInterface(cls)) {
                    mappers.add(cls);
                } else if (isEntity(cls)) {
                    entities.add(cls);
                } else if (isTypeHandler(cls)) {
                    typeHandlers.add(cls);
                } else if (isInterceptor(cls)) {
                    interceptors.add(cls);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[mybatis] class classification skipped: " + cls.getName() + " (" + t + ")");
            }
        }
        // 实体先刷新 TableInfo，再重建引用它的 Mapper（保证 BaseMapper CRUD 用新列）
        for (Class<?> entity : entities) {
            reloadEntity(entity);
        }
        for (Class<?> mapper : mappers) {
            reloadMapper(mapper);
        }
        for (Class<?> handler : typeHandlers) {
            reregisterTypeHandler(handler);
        }
        for (Class<?> interceptor : interceptors) {
            HotReloadLog.info("[mybatis] interceptor redefined (instance hot-swapped, no re-register needed): "
                    + interceptor.getName());
        }
    }

    /**
     * 新增类文件（尚未被 JVM 加载）自动注册：按候选 ClassLoader 加载类名后复用 {@link #handle(List)}，
     * 同一批内先初始化实体 TableInfo、再注册 Mapper；非目标类/加载失败/重复类名安全跳过。
     */
    static void handleAdded(Collection<String> classNames) {
        if (classNames == null || classNames.isEmpty()) {
            return;
        }
        Set<String> pendingNames = new LinkedHashSet<>();
        for (String className : classNames) {
            if (className != null && !className.isBlank()) {
                pendingNames.add(className);
            }
        }
        if (pendingNames.isEmpty()) {
            return;
        }
        List<ClassLoader> classLoaders = candidateClassLoaders();
        List<Class<?>> loaded = new ArrayList<>();
        for (String className : pendingNames) {
            Class<?> type = loadAddedClass(className, classLoaders);
            if (type != null) {
                loaded.add(type);
            }
        }
        if (loaded.isEmpty()) {
            return;
        }
        try {
            handle(loaded);
        } catch (Throwable t) {
            HotReloadLog.warn("[mybatis] added class handling failed: " + t, t);
        }
    }

    private static List<ClassLoader> candidateClassLoaders() {
        List<ClassLoader> loaders = new ArrayList<>();
        addClassLoader(loaders, Thread.currentThread().getContextClassLoader());
        addClassLoader(loaders, MyBatisMapperReloader.class.getClassLoader());
        for (Configuration configuration : MyBatisConfigurations.all()) {
            addClassLoader(loaders, configuration.getClass().getClassLoader());
        }
        addClassLoader(loaders, Configuration.class.getClassLoader());
        return loaders;
    }

    private static void addClassLoader(List<ClassLoader> loaders, ClassLoader loader) {
        if (loader != null && !loaders.contains(loader)) {
            loaders.add(loader);
        }
    }

    private static Class<?> loadAddedClass(String className, List<ClassLoader> loaders) {
        for (ClassLoader loader : loaders) {
            try {
                return Class.forName(className, false, loader);
            } catch (Throwable ignored) {
                // try next candidate class loader
            }
        }
        HotReloadLog.debug("[mybatis] added class not loadable, skip: " + className);
        return null;
    }

    // ------------------------------------------------------------------ Mapper 注解 SQL

    private static void reloadMapper(Class<?> mapper) {
        String namespace = mapper.getName();
        for (Configuration configuration : MyBatisConfigurations.all()) {
            try {
                // 含 XML 语句的 Mapper 交给 XML 重载器处理，避免注解重注册误伤 XML 语句
                if (hasXmlStatement(configuration, namespace)) {
                    HotReloadLog.debug("[mybatis] mapper " + namespace + " has xml statements, skip annotation reload");
                    continue;
                }
                MapperRegistry registry = configuration.getMapperRegistry();
                boolean mpRegistry = isMybatisPlusRegistry(registry);
                boolean alreadyRegistered = registry.hasMapper(mapper);
                if (mpRegistry) {
                    if (alreadyRegistered) {
                        removeMapperReflective(configuration, mapper);
                    }
                    clearMapperRegistryCache(configuration, mapper);
                }
                // 清理注解 / BaseMapper 注入的旧语句与 namespace 级缓存，再重新注册
                removeInjectedStatements(configuration, namespace);
                clearLoadedResource(configuration, namespace);
                if (mpRegistry) {
                    registry.addMapper(mapper);
                } else if (alreadyRegistered) {
                    // 纯 MyBatis：已注册 Mapper 保留代理工厂，仅重解析注解语句
                    new MapperAnnotationBuilder(configuration, mapper).parse();
                } else {
                    // 纯 MyBatis：新增 Mapper 通过 MapperRegistry.addMapper 注册并解析注解语句
                    registry.addMapper(mapper);
                }
                HotReloadLog.info("[mybatis] mapper reloaded: " + namespace + " (statements rebuilt)");
            } catch (Throwable t) {
                HotReloadLog.warn("[mybatis] mapper reload failed for " + namespace + ": " + t, t);
            }
        }
    }

    private static boolean hasXmlStatement(Configuration configuration, String namespace) throws Exception {
        Map<String, Object> mappedStatements = mapField(configuration, "mappedStatements");
        if (mappedStatements == null) {
            return false;
        }
        String prefix = namespace + ".";
        for (String key : mappedStatements.keySet()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            Object value = mappedStatements.get(key);
            if (value instanceof MappedStatement statement) {
                String resource = statement.getResource();
                if (resource != null && resource.toLowerCase(Locale.ROOT).contains(".xml")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 移除该 Mapper 注解 / BaseMapper 注入的语句（resource 不指向 .xml），XML 语句保留。
     * 同时清理 namespace 级的 resultMap / parameterMap / keyGenerator / sqlFragment / cache 缓存。
     */
    private static void removeInjectedStatements(Configuration configuration, String namespace) throws Exception {
        Map<String, Object> mappedStatements = mapField(configuration, "mappedStatements");
        if (mappedStatements != null) {
            String prefix = namespace + ".";
            for (String key : new ArrayList<>(mappedStatements.keySet())) {
                if (!key.startsWith(prefix)) {
                    continue;
                }
                Object value = mappedStatements.get(key);
                if (value instanceof MappedStatement statement) {
                    String resource = statement.getResource();
                    if (resource != null && resource.toLowerCase(Locale.ROOT).contains(".xml")) {
                        continue;
                    }
                }
                mappedStatements.remove(key);
            }
        }
        for (String fieldName : new String[]{"resultMaps", "parameterMaps", "keyGenerators", "sqlFragments"}) {
            removeByNamespacePrefix(configuration, fieldName, namespace);
        }
        for (String fieldName : new String[]{"caches", "cacheRefMap"}) {
            Map<String, Object> map = mapField(configuration, fieldName);
            if (map != null) {
                map.remove(namespace);
            }
        }
    }

    private static void removeByNamespacePrefix(Configuration configuration, String fieldName, String namespace)
            throws Exception {
        Map<String, Object> map = mapField(configuration, fieldName);
        if (map == null) {
            return;
        }
        String prefix = namespace + ".";
        for (String key : new ArrayList<>(map.keySet())) {
            if (key.startsWith(prefix)) {
                map.remove(key);
            }
        }
    }

    private static void clearLoadedResource(Configuration configuration, String namespace) {
        try {
            String simpleName = namespace.substring(namespace.lastIndexOf('.') + 1);
            Set<String> loadedResources = setField(configuration, "loadedResources");
            if (loadedResources != null) {
                loadedResources.removeIf(resource -> resource != null
                        && (resource.contains(namespace)
                        || resource.contains(namespace.replace('.', '/'))
                        || resource.contains(simpleName)));
            }
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private static boolean isMybatisPlusRegistry(MapperRegistry registry) {
        return MP_PRESENT && registry.getClass().getName().startsWith("com.baomidou.mybatisplus.");
    }

    /**
     * MP 的 SQL 注入器用 GlobalConfig.mapperRegistryCache 记录已注入过的 Mapper 类，
     * 重新注册前需清除对应项，否则 BaseMapper CRUD 注入会被跳过。
     */
    private static void clearMapperRegistryCache(Configuration configuration, Class<?> mapper) {
        try {
            Class<?> utils = Class.forName("com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils",
                    false, MyBatisMapperReloader.class.getClassLoader());
            Object cache = utils.getMethod("getMapperRegistryCache", Configuration.class)
                    .invoke(null, configuration);
            if (cache instanceof Set<?> entries) {
                entries.remove(mapper.toString());
                entries.remove(mapper.getName());
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[mybatis] mapper registry cache clear skipped for " + mapper.getName() + ": " + t);
        }
    }

    // ------------------------------------------------------------------ 实体 TableInfo

    private static void reloadEntity(Class<?> entity) {
        if (!MP_PRESENT) {
            return;
        }
        for (Configuration configuration : MyBatisConfigurations.all()) {
            try {
                reinitTableInfo(configuration, entity);
                MapperRegistry registry = configuration.getMapperRegistry();
                for (Class<?> mapper : registry.getMappers()) {
                    if (entity.equals(baseMapperEntity(mapper))) {
                        reloadMapper(mapper);
                    }
                }
                HotReloadLog.info("[mybatis] entity table info rebuilt: " + entity.getName());
            } catch (Throwable t) {
                HotReloadLog.warn("[mybatis] entity reload failed for " + entity.getName() + ": " + t, t);
            }
        }
    }

    private static void reinitTableInfo(Configuration configuration, Class<?> entity) throws Exception {
        Class<?> helper = Class.forName("com.baomidou.mybatisplus.core.metadata.TableInfoHelper");
        helper.getMethod("remove", Class.class).invoke(null, entity);
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(configuration, "hotreload-tableinfo");
        helper.getMethod("initTableInfo", MapperBuilderAssistant.class, Class.class).invoke(null, assistant, entity);
    }

    // ------------------------------------------------------------------ typeHandler / Interceptor

    private static void reregisterTypeHandler(Class<?> handler) {
        for (Configuration configuration : MyBatisConfigurations.all()) {
            try {
                TypeHandlerRegistry registry = configuration.getTypeHandlerRegistry();
                registry.register(handler);
                HotReloadLog.info("[mybatis] type handler re-registered: " + handler.getName());
            } catch (Throwable t) {
                HotReloadLog.warn("[mybatis] type handler re-register failed for " + handler.getName() + ": " + t, t);
            }
        }
    }

    // ------------------------------------------------------------------ 探测与判定

    private static boolean isMapperInterface(Class<?> cls) {
        if (!cls.isInterface()) {
            return false;
        }
        if (cls.isAnnotationPresent(Mapper.class)) {
            return true;
        }
        return MP_PRESENT && isBaseMapper(cls);
    }

    private static boolean isBaseMapper(Class<?> cls) {
        try {
            Class<?> baseMapper = Class.forName("com.baomidou.mybatisplus.core.mapper.BaseMapper");
            return baseMapper.isAssignableFrom(cls);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isEntity(Class<?> cls) {
        if (!MP_PRESENT) {
            return false;
        }
        for (String annotation : ENTITY_ANNOTATIONS) {
            try {
                Class<? extends java.lang.annotation.Annotation> annotationType =
                        Class.forName(annotation).asSubclass(java.lang.annotation.Annotation.class);
                if (cls.isAnnotationPresent(annotationType)) {
                    return true;
                }
            } catch (Throwable ignored) {
                // ignore
            }
        }
        return false;
    }

    private static boolean isTypeHandler(Class<?> cls) {
        return TypeHandler.class.isAssignableFrom(cls);
    }

    private static boolean isInterceptor(Class<?> cls) {
        return Interceptor.class.isAssignableFrom(cls);
    }

    private static Class<?> baseMapperEntity(Class<?> mapper) {
        try {
            Class<?> baseMapper = Class.forName("com.baomidou.mybatisplus.core.mapper.BaseMapper");
            if (!baseMapper.isAssignableFrom(mapper)) {
                return null;
            }
            Class<?> entity = extractEntity(baseMapper, mapper.getGenericSuperclass());
            if (entity == null) {
                for (Type iface : mapper.getGenericInterfaces()) {
                    entity = extractEntity(baseMapper, iface);
                    if (entity != null) {
                        break;
                    }
                }
            }
            return entity;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Class<?> extractEntity(Class<?> baseMapper, Type type) {
        if (type instanceof ParameterizedType parameterized) {
            if (parameterized.getRawType() == baseMapper) {
                Type arg = parameterized.getActualTypeArguments()[0];
                if (arg instanceof Class<?> entity) {
                    return entity;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 反射工具

    private static void removeMapperReflective(Configuration configuration, Class<?> mapper) throws Exception {
        MapperRegistry registry = configuration.getMapperRegistry();
        Method method = registry.getClass().getDeclaredMethod("removeMapper", Class.class);
        method.setAccessible(true);
        method.invoke(registry, mapper);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapField(Object target, String fieldName) throws Exception {
        Object value = field(target, fieldName);
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    @SuppressWarnings("unchecked")
    private static Set<String> setField(Object target, String fieldName) throws Exception {
        Object value = field(target, fieldName);
        return value instanceof Set<?> set ? (Set<String>) set : null;
    }

    private static Object field(Object target, String fieldName) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        return null;
    }

    private static boolean detectMybatisPlus() {
        try {
            Class.forName("com.baomidou.mybatisplus.core.MybatisMapperRegistry", false,
                    MyBatisMapperReloader.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
