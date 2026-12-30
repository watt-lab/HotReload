package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PowerJob 处理器热注册器（包内私有）。
 *
 * <p>PowerJob 4.x（已核对 4.3.x 源码）的结构：</p>
 * <ul>
 *     <li>任务处理器实现 {@code tech.powerjob.worker.core.processor.sdk.BasicProcessor}；</li>
 *     <li>{@code tech.powerjob.worker.PowerJobWorker} 持有 {@code workerRuntime} 字段，
 *     {@code tech.powerjob.worker.common.WorkerRuntime} 持有 {@code processorLoader} 字段；</li>
 *     <li>默认加载器 {@code tech.powerjob.worker.processor.PowerJobProcessorLoader} 用
 *     {@code def2Bean: Map<ProcessorDefinition, ProcessorBean>} 缓存「处理器定义 → 处理器单例」，
 *     每个定义只构建一次，之后不再重建；</li>
 *     <li>{@code ProcessorDefinition.processorInfo} 为处理器类全名（Spring Bean 场景），
 *     或 {@code 类全名#方法名}（{@code @PowerJobHandler} 方法场景）。</li>
 * </ul>
 *
 * <p>类重定义后这里负责：定位活跃 Spring 上下文里的 {@code PowerJobWorker} / {@code WorkerRuntime} /
 * {@code ProcessorLoader}（或旧版 {@code ProcessorBeanFactory} 候选）Bean，清掉处理器缓存中归属
 * 被重定义类的条目，使下次 {@code load(definition)} 重新走 {@code ProcessorFactory.build}
 * （Spring 工厂会拿到刷新后的新 Bean）；方法处理器（{@code processorInfo} 含 {@code #}）同时从
 * {@code BuildInSpringMethodProcessorFactory.jobHandlerRepository} 移除已登记的方法名，避免重新
 * 构建时抛 {@code naming conflicts}。只清理归属被重定义类的缓存条目，其它处理器与其它 Bean 不受影响。</p>
 *
 * <p>限制：PowerJob 是可选依赖，主代码不引用其任何类型，全部通过类存在守卫 + 类名/反射探测访问，
 * 并做多候选字段名探测；PowerJob 版本结构不同或 Worker/加载器不在 Spring 上下文（或自定义
 * {@code ProcessorLoader} 自建缓存）时，只清理可定位的 Map 缓存字段；找不到任何候选则安全跳过并记
 * debug 日志。单个加载器/字段清理失败被隔离并告警，不向调用方抛异常。</p>
 */
final class SpringPowerJobRefresher {

    private static final String BASIC_PROCESSOR = "tech.powerjob.worker.core.processor.sdk.BasicProcessor";

    /** 可能持有处理器加载器/缓存的 Bean 类型（4.3.x 当前结构 + 可能的旧版/变体候选）。 */
    private static final String[] WORKER_TYPES = {
            "tech.powerjob.worker.PowerJobWorker",
            "tech.powerjob.worker.common.WorkerRuntime",
            "tech.powerjob.worker.processor.ProcessorLoader",
            "tech.powerjob.worker.processor.PowerJobProcessorLoader",
            "tech.powerjob.worker.processor.ProcessorBeanFactory",
            "tech.powerjob.worker.extension.processor.ProcessorBeanFactory",
            "tech.powerjob.worker.core.processor.ProcessorBeanFactory"
    };

    /** 从 Worker / Runtime 向下钻取处理器加载器的字段名候选。 */
    private static final String[] HOLDER_FIELDS = {
            "processorLoader", "processorBeanFactory", "processorFactory", "workerRuntime", "loader"
    };

    private static final int MAX_HOLDER_DEPTH = 3;

    /** 处理器缓存 Map 的字段名候选（4.3.x 为 {@code def2Bean}）。 */
    private static final String[] CACHE_FIELD_NAMES = {
            "def2Bean", "processorBeanMap", "processorMap", "processorCache", "cache", "processors"
    };

    private static final String PROCESSOR_DEFINITION_SUFFIX = "ProcessorDefinition";
    private static final String PROCESSOR_BEAN_SUFFIX = "ProcessorBean";
    private static final String METHOD_PROCESSOR_FACTORY =
            "tech.powerjob.worker.processor.impl.BuildInSpringMethodProcessorFactory";
    private static final String METHOD_PROCESSOR_FACTORY_SIMPLE_NAME = "BuildInSpringMethodProcessorFactory";
    private static final String METHOD_HANDLER_REPOSITORY_FIELD = "jobHandlerRepository";
    private static final String PROCESSOR_FACTORY_LIST_FIELD = "processorFactoryList";

    private SpringPowerJobRefresher() {
    }

    /**
     * 对被重定义的类，清理 PowerJob 处理器缓存中归属这些类的旧处理器，使其下次被加载时重新创建。
     *
     * @param classes 本次被重定义的类（null/空、非 BasicProcessor 实现、PowerJob 不在 classpath 时 no-op）
     */
    static void refreshForClasses(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        List<Class<?>> targets = new ArrayList<>();
        for (Class<?> cls : classes) {
            if (cls != null) {
                targets.add(cls);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        List<ConfigurableApplicationContext> contexts = SpringContextRegistry.activeContexts();
        ClassLoader loader = selectLoader(contexts);
        Class<?> basicProcessorType = loadClass(BASIC_PROCESSOR, loader);
        if (basicProcessorType == null) {
            HotReloadLog.debug("[spring] powerjob is not on the classpath, processor refresh skipped");
            return;
        }
        Map<String, Class<?>> processorClasses = new LinkedHashMap<>();
        for (Class<?> cls : targets) {
            try {
                if (basicProcessorType.isAssignableFrom(cls)) {
                    processorClasses.put(cls.getName(), cls);
                }
            } catch (Throwable ignored) {
                // 类层次异常（极端类加载场景）时跳过该类
            }
        }
        if (processorClasses.isEmpty()) {
            return;
        }

        List<Object> holders = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ConfigurableApplicationContext context : contexts) {
            if (context == null) {
                continue;
            }
            try {
                collectHolders(context, holders, seen);
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot inspect powerjob worker beans in "
                        + SpringFieldSupport.safeName(context) + ": " + t);
            }
        }
        if (holders.isEmpty()) {
            HotReloadLog.debug("[spring] powerjob worker/processor loader bean not found in Spring context, "
                    + "processor refresh skipped for " + processorClasses.keySet());
            return;
        }

        int removed = 0;
        Set<String> methodHandlerNames = new LinkedHashSet<>();
        for (Object holder : holders) {
            try {
                removed += clearProcessorCache(holder, processorClasses, methodHandlerNames);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] powerjob processor cache clear failed for "
                        + holder.getClass().getName() + ": " + t, t);
            }
        }
        if (removed <= 0) {
            HotReloadLog.debug("[spring] no cached powerjob processor found for " + processorClasses.keySet());
            return;
        }
        try {
            clearMethodHandlerNames(holders, methodHandlerNames, loader);
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] powerjob method handler registry clear failed: " + t, t);
        }
        HotReloadLog.info("[spring] powerjob processor cache cleared for " + processorClasses.keySet()
                + " (" + removed + " cached processor(s) removed)");
    }

    // ------------------------------------------------------------------
    // 定位 Worker / 加载器 / 缓存
    // ------------------------------------------------------------------

    private static void collectHolders(ConfigurableApplicationContext context,
                                       List<Object> holders,
                                       Set<Object> seen) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        for (String typeName : WORKER_TYPES) {
            String[] beanNames;
            try {
                beanNames = SpringFieldSupport.findBeansOfType(factory, typeName);
            } catch (Throwable t) {
                continue;
            }
            for (String beanName : beanNames) {
                try {
                    Object bean = factory.getBean(beanName);
                    collectHolder(bean, holders, seen, 0);
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] cannot resolve powerjob bean '" + beanName + "': " + t);
                }
            }
        }
    }

    /**
     * 记录候选对象，并沿 {@link #HOLDER_FIELDS} 向下钻取（PowerJobWorker → WorkerRuntime → ProcessorLoader）。
     */
    private static void collectHolder(Object candidate, List<Object> holders, Set<Object> seen, int depth) {
        if (candidate == null || !seen.add(candidate)) {
            return;
        }
        holders.add(candidate);
        if (depth >= MAX_HOLDER_DEPTH) {
            return;
        }
        for (String fieldName : HOLDER_FIELDS) {
            try {
                Object nested = SpringFieldSupport.readField(candidate, fieldName);
                if (nested != null) {
                    collectHolder(nested, holders, seen, depth + 1);
                }
            } catch (Throwable ignored) {
                // 非持有者 Bean 没有该字段属正常情况
            }
        }
    }

    /**
     * 清理单个候选对象（加载器/工厂/Worker）内部处理器缓存中归属被重定义类的条目。
     *
     * @return 移除的缓存条目数
     */
    private static int clearProcessorCache(Object holder,
                                           Map<String, Class<?>> processorClasses,
                                           Set<String> methodHandlerNames) {
        int removed = 0;
        for (Field field : findMapFields(holder.getClass())) {
            try {
                Object value = field.get(holder);
                if (!(value instanceof Map<?, ?> map) || !isProcessorCacheField(field, map)) {
                    continue;
                }
                List<Object> staleKeys = new ArrayList<>();
                synchronized (map) {
                    for (Object key : map.keySet()) {
                        if (matchesProcessorEntry(key, map.get(key), processorClasses)) {
                            staleKeys.add(key);
                        }
                    }
                    for (Object key : staleKeys) {
                        boolean existed = map.containsKey(key);
                        map.remove(key);
                        if (existed) {
                            removed++;
                        }
                    }
                }
                for (Object key : staleKeys) {
                    String methodName = methodNameOf(processorInfoOf(key), processorClasses.keySet());
                    if (methodName != null) {
                        methodHandlerNames.add(methodName);
                    }
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot clear powerjob cache field '" + field.getName()
                        + "' on " + holder.getClass().getName() + ": " + t);
            }
        }
        return removed;
    }

    private static List<Field> findMapFields(Class<?> type) {
        List<Field> result = new ArrayList<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                if (!Map.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    result.add(field);
                } catch (Throwable ignored) {
                    // 不可访问的字段跳过
                }
            }
        }
        return result;
    }

    /**
     * 判断 Map 字段是否为处理器缓存：字段名命中候选，或条目键/值类型是 ProcessorDefinition / ProcessorBean。
     */
    private static boolean isProcessorCacheField(Field field, Map<?, ?> map) {
        if (field.getName() != null && Arrays.asList(CACHE_FIELD_NAMES).contains(field.getName())) {
            return true;
        }
        try {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object key = entry.getKey();
                Object value = entry.getValue();
                if (key != null && key.getClass().getName().endsWith(PROCESSOR_DEFINITION_SUFFIX)) {
                    return true;
                }
                if (value != null && value.getClass().getName().endsWith(PROCESSOR_BEAN_SUFFIX)) {
                    return true;
                }
                // 只看第一条，避免遍历大 Map
                break;
            }
        } catch (Throwable ignored) {
            // 类型探测失败不影响按字段名判定
        }
        return false;
    }

    /**
     * 缓存条目是否归属被重定义的类：按键上的处理器定义信息，或按缓存值里的处理器实例目标类判断。
     */
    private static boolean matchesProcessorEntry(Object key, Object value, Map<String, Class<?>> processorClasses) {
        Set<String> classNames = processorClasses.keySet();
        String info = processorInfoOf(key);
        if (info != null) {
            for (String className : classNames) {
                if (info.equals(className) || info.startsWith(className + "#")) {
                    return true;
                }
            }
        }
        if (key instanceof Class<?> keyClass && matchesClassName(keyClass.getName(), classNames)) {
            return true;
        }
        Object processor = processorOf(value);
        if (processor != null) {
            Class<?> target = SpringFieldSupport.targetClass(processor);
            if (target != null && matchesClassName(target.getName(), classNames)) {
                return true;
            }
            return false;
        }
        return value != null && matchesClassName(value.getClass().getName(), classNames);
    }

    private static boolean matchesClassName(String name, Set<String> classNames) {
        if (name == null || classNames.isEmpty()) {
            return false;
        }
        if (classNames.contains(name)) {
            return true;
        }
        for (String className : classNames) {
            // 内部类 / 匿名类 / CGLIB 代理类名
            if (name.startsWith(className + "$")) {
                return true;
            }
        }
        return false;
    }

    private static String processorInfoOf(Object key) {
        if (key == null) {
            return null;
        }
        if (key instanceof String s) {
            return s;
        }
        if (key instanceof Class<?> c) {
            return c.getName();
        }
        Object info = SpringFieldSupport.readField(key, "processorInfo");
        if (info instanceof String s) {
            return s;
        }
        Method getter = SpringFieldSupport.findMethod(key.getClass(), "getProcessorInfo");
        Object value = SpringFieldSupport.invokeForValue(key, getter);
        return value instanceof String s ? s : null;
    }

    /**
     * 取 ProcessorBean 里的处理器对象（字段 {@code processor} 或 getter {@code getProcessor()}）。
     */
    private static Object processorOf(Object processorBean) {
        if (processorBean == null) {
            return null;
        }
        Object processor = SpringFieldSupport.readField(processorBean, "processor");
        if (processor != null) {
            return processor;
        }
        if (processorBean.getClass().getName().endsWith(PROCESSOR_BEAN_SUFFIX)) {
            Method getter = SpringFieldSupport.findMethod(processorBean.getClass(), "getProcessor");
            return SpringFieldSupport.invokeForValue(processorBean, getter);
        }
        return null;
    }

    /**
     * 从 {@code 类全名#方法名} 形式的 processorInfo 取出方法名（仅当类名命中本次重定义类时）。
     */
    private static String methodNameOf(String processorInfo, Set<String> classNames) {
        if (processorInfo == null || classNames.isEmpty()) {
            return null;
        }
        int hash = processorInfo.indexOf('#');
        if (hash <= 0 || hash >= processorInfo.length() - 1) {
            return null;
        }
        String className = processorInfo.substring(0, hash);
        if (!classNames.contains(className)) {
            return null;
        }
        String rest = processorInfo.substring(hash + 1);
        int nextHash = rest.indexOf('#');
        String methodName = nextHash >= 0 ? rest.substring(0, nextHash) : rest;
        return methodName.isBlank() ? null : methodName;
    }

    /**
     * {@code BuildInSpringMethodProcessorFactory} 用静态列表登记已注册的方法处理器名；不清掉的话，
     * 清缓存后重新 build 会抛 {@code jobhandler[name] naming conflicts}。
     */
    private static void clearMethodHandlerNames(List<Object> holders, Set<String> names, ClassLoader loader) {
        if (names == null || names.isEmpty()) {
            return;
        }
        Set<Class<?>> factoryTypes = new LinkedHashSet<>();
        for (Object holder : holders) {
            Object factoryList = SpringFieldSupport.readField(holder, PROCESSOR_FACTORY_LIST_FIELD);
            if (factoryList instanceof Collection<?> collection) {
                for (Object factory : collection) {
                    if (factory != null) {
                        factoryTypes.add(factory.getClass());
                    }
                }
            }
        }
        Class<?> knownType = loadClass(METHOD_PROCESSOR_FACTORY, loader);
        if (knownType != null) {
            factoryTypes.add(knownType);
        }
        boolean cleared = false;
        for (Class<?> type : factoryTypes) {
            String typeName = type.getName();
            if (!METHOD_PROCESSOR_FACTORY.equals(typeName)
                    && !typeName.endsWith("." + METHOD_PROCESSOR_FACTORY_SIMPLE_NAME)) {
                continue;
            }
            Field field = findStaticField(type, METHOD_HANDLER_REPOSITORY_FIELD);
            if (field == null) {
                continue;
            }
            try {
                Object repository = field.get(null);
                if (!(repository instanceof Collection<?> collection)) {
                    continue;
                }
                Iterator<?> iterator = collection.iterator();
                while (iterator.hasNext()) {
                    Object item = iterator.next();
                    if (item instanceof String s && names.contains(s)) {
                        iterator.remove();
                        cleared = true;
                    }
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot clear powerjob method handler registry on "
                        + typeName + ": " + t);
            }
        }
        if (cleared) {
            HotReloadLog.debug("[spring] powerjob method handler name(s) cleared: " + names);
        }
    }

    private static Field findStaticField(Class<?> type, String name) {
        if (type == null || name == null) {
            return null;
        }
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                if (!Modifier.isStatic(field.getModifiers())) {
                    return null;
                }
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                // 继续向父类查找
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot access static field " + c.getName() + "." + name + ": " + t);
                return null;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 类加载辅助
    // ------------------------------------------------------------------

    private static ClassLoader selectLoader(List<ConfigurableApplicationContext> contexts) {
        for (ConfigurableApplicationContext context : contexts) {
            try {
                ClassLoader loader = context.getClassLoader();
                if (loader != null) {
                    return loader;
                }
            } catch (Throwable ignored) {
                // try next loader
            }
            try {
                ClassLoader loader = context.getBeanFactory().getBeanClassLoader();
                if (loader != null) {
                    return loader;
                }
            } catch (Throwable ignored) {
                // try next loader
            }
        }
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        return tccl != null ? tccl : SpringPowerJobRefresher.class.getClassLoader();
    }

    private static Class<?> loadClass(String name, ClassLoader loader) {
        try {
            ClassLoader effective = loader != null ? loader : SpringPowerJobRefresher.class.getClassLoader();
            return Class.forName(name, false, effective);
        } catch (Throwable notPresent) {
            return null;
        }
    }
}
