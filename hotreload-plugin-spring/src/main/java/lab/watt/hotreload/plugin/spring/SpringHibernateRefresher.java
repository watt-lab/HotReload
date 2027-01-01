package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.api.RestartRequestBus;
import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.WeakHashMap;

/**
 * Hibernate / JPA 实体映射热更新器（包内私有）。
 *
 * <p><b>可行性结论（基于本地离线仓库 {@code org.hibernate.orm:hibernate-core:6.2.28.Final} 与
 * spring-orm 7.0.9 的 javap 核对）：</b>HotSwapAgent 的「启动期包一层 EntityManagerFactory/SessionFactory 代理、
 * 实体变化后整份配置重建并换入代理」路线依赖启动期改写，本插件（仅类重定义后的刷新钩子）无法替换已被
 * Spring、{@code EntityManagerFactoryInfo}、事务管理器、Spring Data Repository、已创建的 EntityManager 持有的
 * SessionFactory 引用，贸然重建只会造成新旧元模型并存与连接泄漏；因此本类不实现路线 A。</p>
 *
 * <p><b>本类实际能力（路线 B：只清缓存，安全兜底）：</b></p>
 * <ul>
 *     <li>识别被重定义的类是否为 JPA 实体相关类：读取类（含父类/接口）上的注解类型名，
 *     匹配 {@code jakarta.persistence.Entity} / {@code MappedSuperclass} / {@code Embeddable} / {@code Converter}
 *     （同时兼容 {@code javax.persistence.*} 同名注解），不引入编译期 jakarta.persistence 依赖；</li>
 *     <li>在活跃 Spring 上下文（{@link SpringContextRegistry#getActiveContexts()}）中定位 Hibernate
 *     {@code SessionFactory} / {@code EntityManagerFactory} Bean：直接是 {@code org.hibernate.SessionFactory}，
 *     或是 Spring 的 EMF（经 {@code EntityManagerFactoryInfo#getNativeEntityManagerFactory()}、
 *     {@code getSessionFactory()}、{@code FactoryBean#getObject()} 或 JPA {@code unwrap(SessionFactory)} 解包）；</li>
 *     <li>清理 Hibernate 缓存：
 *     {@code SessionFactory#getCache()}（{@code org.hibernate.cache.spi.CacheImplementor}）的
 *     {@code evictAllRegions()}（二级缓存/自然 ID/集合/查询结果区域；不存在时退回 {@code evictAll()}）；
 *     以及 Hibernate 6.2 {@code QueryEngine#getInterpretationCache()} 的
 *     {@code QueryInterpretationCacheStandardImpl} 内部 HQL 解释缓存、查询计划缓存、原生查询参数缓存
 *     （字段 {@code hqlInterpretationCache} / {@code queryPlanCache} / {@code nativeQueryParamCache}，
 *     已用真实 SessionFactory 验证执行 HQL 后缓存计数可从 2/2 清到 0/0）。</li>
 * </ul>
 *
 * <p><b>能力边界（重要）：</b>完整的实体结构变更（增删列/改 @Column/@Table/关联映射、改实体继承等）会让
 * Hibernate 已构建的 metamodel（{@code EntityPersister}、属性映射、SQL 生成、命名查询等）过期，这部分不会随
 * 本类热更新；上下文刷新时记录实体映射指纹，实体结构/映射变更会通过 {@code RestartRequestBus} 自动请求
 * Fast Restart，避免半坏状态。本类同时清理 Hibernate 的二级缓存与查询解释/计划缓存，保证普通类重定义后
 * 缓存里不残留旧的查询结果/执行计划。修改实体方法体（getter/setter/业务方法）由 JVM 类重定义直接生效，不受影响。</p>
 *
 * <p>Hibernate 属于可选依赖：主代码不引用其任何类型，全部通过类存在守卫 + 反射访问；Hibernate 不在 classpath、
 * 无可用的 SessionFactory/EMF Bean、非实体类、空/null 输入均安全跳过并记录 debug 日志；单个 Bean/工厂的异常
 * 被隔离，不向调用方抛出。</p>
 */
final class SpringHibernateRefresher {

    private static final String HIBERNATE_SESSION_FACTORY = "org.hibernate.SessionFactory";
    private static final String HIBERNATE_CACHE_IMPLEMENTOR = "org.hibernate.cache.spi.CacheImplementor";
    private static final String HIBERNATE_CACHE = "org.hibernate.Cache";
    private static final String JAKARTA_ENTITY_MANAGER_FACTORY = "jakarta.persistence.EntityManagerFactory";

    /** 启动/上下文刷新时记录的 JPA 实体映射指纹（弱引用 Class 键），用于检测结构/映射变更。 */
    private static final Map<Class<?>, String> MAPPING_FINGERPRINTS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final Set<String> TRANSIENT_ANNOTATIONS = Set.of(
            "jakarta.persistence.Transient",
            "javax.persistence.Transient",
            "org.springframework.data.annotation.Transient");

    private static final List<String> MAPPING_ANNOTATION_PREFIXES = List.of(
            "jakarta.persistence.", "javax.persistence.", "org.hibernate.",
            "jakarta.validation.", "javax.validation.");

    private static final Set<String> JPA_ENTITY_ANNOTATIONS = Set.of(
            "jakarta.persistence.Entity",
            "jakarta.persistence.MappedSuperclass",
            "jakarta.persistence.Embeddable",
            "jakarta.persistence.Converter",
            "javax.persistence.Entity",
            "javax.persistence.MappedSuperclass",
            "javax.persistence.Embeddable",
            "javax.persistence.Converter"
    );

    /** Spring 包装 Bean（EntityManagerFactoryInfo / FactoryBean）暴露原生 SessionFactory 的无参方法。 */
    private static final String[] UNWRAP_METHOD_NAMES = {
            "getNativeEntityManagerFactory",
            "getSessionFactory",
            "getObject"
    };

    /** Hibernate 6.2 QueryInterpretationCacheStandardImpl 的缓存 Map 字段（已用 javap 核对）。 */
    private static final String[] QUERY_INTERPRETATION_CACHE_FIELDS = {
            "hqlInterpretationCache",
            "queryPlanCache",
            "nativeQueryParamCache"
    };

    private static final String[] CACHE_EVICT_FALLBACK_METHODS = {
            "evictEntityData",
            "evictNaturalIdData",
            "evictCollectionData",
            "evictDefaultQueryRegion",
            "evictQueryRegions"
    };

    private SpringHibernateRefresher() {
    }

    /**
     * 类重定义后，对 JPA 实体相关类清理活跃 Spring 上下文中 Hibernate SessionFactory 的缓存；
     * 检测到实体结构/映射指纹变化时自动请求 Fast Restart。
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
        List<Class<?>> jpaClasses = new ArrayList<>();
        for (Class<?> cls : targets) {
            if (isJpaEntityRelated(cls)) {
                jpaClasses.add(cls);
            }
        }
        if (jpaClasses.isEmpty()) {
            HotReloadLog.debug("[spring] no redefined class is a JPA entity/mapped-superclass/embeddable/converter, "
                    + "skip Hibernate refresh");
            return;
        }
        List<Class<?>> mappingDrifts = new ArrayList<>();
        for (Class<?> cls : jpaClasses) {
            String current = mappingFingerprint(cls);
            String baseline = MAPPING_FINGERPRINTS.get(cls);
            if (baseline == null) {
                // 动态 attach 等场景没有启动基线：记录当前指纹，下次变更再判定
                MAPPING_FINGERPRINTS.put(cls, current);
            } else if (!baseline.equals(current)) {
                MAPPING_FINGERPRINTS.put(cls, current);
                mappingDrifts.add(cls);
            }
        }
        if (!mappingDrifts.isEmpty()) {
            String reason = "Hibernate/JPA entity structure or mapping changed: " + classNames(mappingDrifts);
            HotReloadLog.warn("[spring] " + reason + " (Hibernate metamodel is stale), requesting Fast Restart");
            RestartRequestBus.requestRestart(reason);
        }
        List<ConfigurableApplicationContext> contexts = SpringContextRegistry.getActiveContexts();
        if (contexts.isEmpty()) {
            HotReloadLog.debug("[spring] no active Spring context, skip Hibernate refresh for "
                    + classNames(jpaClasses));
            return;
        }
        for (ConfigurableApplicationContext context : contexts) {
            try {
                refreshContext(context, jpaClasses);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] Hibernate refresh failed for context '"
                        + SpringFieldSupport.safeName(context) + "': " + t, t);
            }
        }
    }

    /**
     * 上下文刷新完成时记录所有 Hibernate 托管实体/MappedSuperclass/Embeddable 的映射指纹，
     * 供后续类重定义检测结构/映射变化并触发 Fast Restart。
     */
    static void captureBaselines(ConfigurableApplicationContext context) {
        if (context == null) {
            return;
        }
        try {
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            ClassLoader loader = resolveLoader(context, factory);
            Class<?> sessionFactoryType = loadClass(HIBERNATE_SESSION_FACTORY, loader);
            Class<?> emfType = loadClass(JAKARTA_ENTITY_MANAGER_FACTORY, loader);
            if (sessionFactoryType == null && emfType == null) {
                return;
            }
            List<Object> sessionFactories = resolveSessionFactories(factory, sessionFactoryType, emfType, loader);
            if (sessionFactories.isEmpty()) {
                // 懒加载 EMF（如 spring.jpa.bootstrap-mode=lazy）：基线捕获时主动取一次，避免漏记基线
                sessionFactories = resolveSessionFactoriesEager(factory, sessionFactoryType, emfType, loader);
            }
            for (Object sessionFactory : sessionFactories) {
                Object metamodel = invokePublicNoArg(sessionFactory, "getMetamodel");
                if (metamodel == null) {
                    continue;
                }
                for (Class<?> managed : metamodelManagedClasses(metamodel)) {
                    MAPPING_FINGERPRINTS.put(managed, mappingFingerprint(managed));
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot capture Hibernate entity baselines: " + t);
        }
    }

    private static List<Object> resolveSessionFactoriesEager(ConfigurableListableBeanFactory factory,
                                                             Class<?> sessionFactoryType,
                                                             Class<?> emfType,
                                                             ClassLoader loader) {
        List<Object> result = new ArrayList<>();
        Set<String> candidateBeanNames = new LinkedHashSet<>();
        addBeanNamesForType(factory, sessionFactoryType, candidateBeanNames);
        addBeanNamesForType(factory, emfType, candidateBeanNames);
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (String beanName : candidateBeanNames) {
            try {
                Object bean = factory.getBean(beanName);
                addUnwrappedSessionFactory(bean, sessionFactoryType, emfType, loader, seen, result);
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot eagerly resolve Hibernate bean '" + beanName
                        + "' for baseline capture: " + t);
            }
        }
        return result;
    }

    private static List<Class<?>> metamodelManagedClasses(Object metamodel) {
        List<Class<?>> result = new ArrayList<>();
        Object managedTypes = invokePublicNoArg(metamodel, "getManagedTypes");
        if (managedTypes == null) {
            managedTypes = invokePublicNoArg(metamodel, "getEntities");
        }
        if (!(managedTypes instanceof Iterable<?> iterable)) {
            return result;
        }
        for (Object type : iterable) {
            if (type == null) {
                continue;
            }
            Object javaType = invokePublicNoArg(type, "getJavaType");
            if (javaType instanceof Class<?> cls) {
                result.add(cls);
            }
        }
        return result;
    }

    /**
     * JPA 实体映射指纹：类层级、类/字段/带注解方法签名与运行时注解（忽略方法体、静态/合成/transient 字段）。
     */
    static String mappingFingerprint(Class<?> type) {
        if (type == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        List<Class<?>> hierarchy = new ArrayList<>();
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            hierarchy.add(0, current);
        }
        for (Class<?> current : hierarchy) {
            out.append("C|").append(current.getName()).append('|')
                    .append(current.getSuperclass() == null ? "" : current.getSuperclass().getName()).append('|');
            TreeSet<String> interfaces = new TreeSet<>();
            for (Class<?> iface : current.getInterfaces()) {
                interfaces.add(iface.getName());
            }
            out.append(String.join(",", interfaces)).append('\n');
            out.append("CA|").append(annotationSignature(current.getDeclaredAnnotations())).append('\n');
            TreeSet<String> fields = new TreeSet<>();
            for (Field field : current.getDeclaredFields()) {
                if (field.isSynthetic() || Modifier.isStatic(field.getModifiers())
                        || Modifier.isTransient(field.getModifiers()) || isTransientAnnotated(field.getDeclaredAnnotations())) {
                    continue;
                }
                fields.add(field.getName() + ":" + field.getType().getName()
                        + ":" + annotationSignature(field.getDeclaredAnnotations()));
            }
            for (String field : fields) {
                out.append("F|").append(field).append('\n');
            }
            TreeSet<String> methods = new TreeSet<>();
            for (Method method : current.getDeclaredMethods()) {
                if (method.isSynthetic() || method.isBridge() || Modifier.isStatic(method.getModifiers())) {
                    continue;
                }
                String annotations = annotationSignature(method.getDeclaredAnnotations());
                if (annotations.isEmpty()) {
                    continue;
                }
                methods.add(method.getName() + ":" + method.getReturnType().getName()
                        + ":" + annotationSignature(method.getParameterAnnotations())
                        + ":" + annotations);
            }
            for (String method : methods) {
                out.append("M|").append(method).append('\n');
            }
        }
        return out.toString();
    }

    private static boolean isTransientAnnotated(Annotation[] annotations) {
        for (Annotation annotation : annotations) {
            if (annotation != null && TRANSIENT_ANNOTATIONS.contains(annotation.annotationType().getName())) {
                return true;
            }
        }
        return false;
    }

    private static String annotationSignature(Annotation[] annotations) {
        TreeSet<String> values = new TreeSet<>();
        if (annotations != null) {
            for (Annotation annotation : annotations) {
                if (annotation == null) {
                    continue;
                }
                String name = annotation.annotationType().getName();
                boolean mapping = false;
                for (String prefix : MAPPING_ANNOTATION_PREFIXES) {
                    if (name.startsWith(prefix)) {
                        mapping = true;
                        break;
                    }
                }
                if (mapping) {
                    values.add(String.valueOf(annotation));
                }
            }
        }
        return String.join(",", values);
    }

    private static String annotationSignature(Annotation[][] parameterAnnotations) {
        TreeSet<String> values = new TreeSet<>();
        if (parameterAnnotations != null) {
            for (Annotation[] annotations : parameterAnnotations) {
                values.add(annotationSignature(annotations));
            }
        }
        return String.join(";", values);
    }

    private static void refreshContext(ConfigurableApplicationContext context, List<Class<?>> jpaClasses) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        ClassLoader loader = resolveLoader(context, factory);
        Class<?> sessionFactoryType = loadClass(HIBERNATE_SESSION_FACTORY, loader);
        if (sessionFactoryType == null) {
            HotReloadLog.debug("[spring] Hibernate is not on the classpath, skip Hibernate refresh");
            return;
        }
        Class<?> emfType = loadClass(JAKARTA_ENTITY_MANAGER_FACTORY, loader);
        List<Object> sessionFactories = resolveSessionFactories(factory, sessionFactoryType, emfType, loader);
        if (sessionFactories.isEmpty()) {
            HotReloadLog.debug("[spring] no Hibernate SessionFactory/EntityManagerFactory bean found, "
                    + "skip Hibernate refresh for " + classNames(jpaClasses));
            return;
        }
        for (Object sessionFactory : sessionFactories) {
            try {
                clearSessionFactoryCaches(sessionFactory, sessionFactoryType, loader, jpaClasses);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] Hibernate cache cleanup failed for SessionFactory "
                        + safeClassName(sessionFactory) + ": " + t, t);
            }
        }
    }

    // ------------------------------------------------------------------
    // JPA 实体相关类识别
    // ------------------------------------------------------------------

    private static boolean isJpaEntityRelated(Class<?> type) {
        if (type == null) {
            return false;
        }
        Deque<Class<?>> queue = new ArrayDeque<>();
        Set<Class<?>> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        queue.add(type);
        while (!queue.isEmpty()) {
            Class<?> current = queue.poll();
            if (current == null || current == Object.class || !visited.add(current)) {
                continue;
            }
            if (hasJpaEntityAnnotation(current)) {
                return true;
            }
            Class<?> superclass = current.getSuperclass();
            if (superclass != null) {
                queue.add(superclass);
            }
            for (Class<?> iface : current.getInterfaces()) {
                queue.add(iface);
            }
        }
        return false;
    }

    private static boolean hasJpaEntityAnnotation(Class<?> type) {
        try {
            for (Annotation annotation : type.getDeclaredAnnotations()) {
                if (annotation != null
                        && JPA_ENTITY_ANNOTATIONS.contains(annotation.annotationType().getName())) {
                    return true;
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read JPA annotations of " + type.getName() + ": " + t);
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 定位 SessionFactory / EntityManagerFactory Bean
    // ------------------------------------------------------------------

    private static List<Object> resolveSessionFactories(ConfigurableListableBeanFactory factory,
                                                        Class<?> sessionFactoryType,
                                                        Class<?> emfType,
                                                        ClassLoader loader) {
        Set<String> candidateBeanNames = new LinkedHashSet<>();
        addBeanNamesForType(factory, sessionFactoryType, candidateBeanNames);
        addBeanNamesForType(factory, emfType, candidateBeanNames);
        // 兜底：已实例化单例里直接是 SessionFactory / EntityManagerFactory 的 Bean（含代理）
        try {
            for (String singletonName : factory.getSingletonNames()) {
                try {
                    Object singleton = factory.getSingleton(singletonName);
                    if (singleton != null && isEntityManagerFactoryRelated(singleton, sessionFactoryType, emfType)) {
                        candidateBeanNames.add(stripAmpersand(singletonName));
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] Hibernate singleton scan skipped: " + t);
        }
        List<Object> result = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (String beanName : candidateBeanNames) {
            try {
                addResolvedSessionFactory(factory, beanName, sessionFactoryType, emfType, loader, seen, result);
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] Hibernate cannot resolve bean '" + beanName + "': " + t);
            }
        }
        return result;
    }

    private static void addResolvedSessionFactory(ConfigurableListableBeanFactory factory,
                                                  String beanName,
                                                  Class<?> sessionFactoryType,
                                                  Class<?> emfType,
                                                  ClassLoader loader,
                                                  Set<Object> seen,
                                                  List<Object> result) {
        if (beanName == null || beanName.isEmpty()) {
            return;
        }
        // 优先取已存在的单例，避免为清理缓存而触发懒加载的 EntityManagerFactory 初始化
        Object product = existingSingleton(factory, beanName);
        addUnwrappedSessionFactory(product, sessionFactoryType, emfType, loader, seen, result);
        Object factoryBean = existingSingleton(factory, "&" + beanName);
        addUnwrappedSessionFactory(factoryBean, sessionFactoryType, emfType, loader, seen, result);
    }

    private static Object existingSingleton(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            if (factory.containsSingleton(beanName)) {
                return factory.getSingleton(beanName);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read Hibernate bean singleton '" + beanName + "': " + t);
        }
        return null;
    }

    private static void addUnwrappedSessionFactory(Object candidate,
                                                   Class<?> sessionFactoryType,
                                                   Class<?> emfType,
                                                   ClassLoader loader,
                                                   Set<Object> seen,
                                                   List<Object> result) {
        if (candidate == null) {
            return;
        }
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Object sessionFactory = resolveSessionFactory(candidate, sessionFactoryType, emfType, loader, 0, visited);
        if (sessionFactory != null && seen.add(sessionFactory)) {
            result.add(sessionFactory);
        }
    }

    private static Object resolveSessionFactory(Object bean,
                                                Class<?> sessionFactoryType,
                                                Class<?> emfType,
                                                ClassLoader loader,
                                                int depth,
                                                Set<Object> visited) {
        if (bean == null || depth > 3 || !visited.add(bean)) {
            return null;
        }
        if (sessionFactoryType.isInstance(bean)) {
            return bean;
        }
        // Spring 的 EntityManagerFactoryInfo（AbstractEntityManagerFactoryBean 的 EMF 代理 / 工厂 Bean）
        // 以及 FactoryBean<SessionFactory> 包装：按方法名反射解包，无需编译期依赖 Spring ORM / JPA
        for (String methodName : UNWRAP_METHOD_NAMES) {
            try {
                Method method = findPublicNoArgMethod(bean.getClass(), methodName);
                if (method == null) {
                    continue;
                }
                Object unwrapped = SpringFieldSupport.invokeForValue(bean, method);
                if (unwrapped == null || unwrapped == bean) {
                    continue;
                }
                Object resolved = resolveSessionFactory(unwrapped, sessionFactoryType, emfType, loader,
                        depth + 1, visited);
                if (resolved != null) {
                    return resolved;
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] Hibernate cannot unwrap bean " + safeClassName(bean)
                        + " via " + methodName + ": " + t);
            }
        }
        if (emfType != null && emfType.isInstance(bean)) {
            try {
                Method unwrap = bean.getClass().getMethod("unwrap", Class.class);
                Object unwrapped = SpringFieldSupport.invokeForValue(bean, unwrap, sessionFactoryType);
                if (unwrapped != null && sessionFactoryType.isInstance(unwrapped)) {
                    return unwrapped;
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] Hibernate EntityManagerFactory.unwrap(SessionFactory) failed for "
                        + safeClassName(bean) + ": " + t);
            }
        }
        return null;
    }

    private static boolean isEntityManagerFactoryRelated(Object bean,
                                                         Class<?> sessionFactoryType,
                                                         Class<?> emfType) {
        if (bean == null) {
            return false;
        }
        if (sessionFactoryType != null && sessionFactoryType.isInstance(bean)) {
            return true;
        }
        return emfType != null && emfType.isInstance(bean);
    }

    // ------------------------------------------------------------------
    // 清理单个 SessionFactory 的缓存
    // ------------------------------------------------------------------

    private static void clearSessionFactoryCaches(Object sessionFactory,
                                                  Class<?> sessionFactoryType,
                                                  ClassLoader loader,
                                                  List<Class<?>> jpaClasses) {
        if (isClosed(sessionFactory, sessionFactoryType)) {
            HotReloadLog.debug("[spring] Hibernate SessionFactory is closed, skip cache cleanup");
            return;
        }
        boolean cacheEvictInvoked = evictSecondLevelAndQueryResultCaches(sessionFactory, sessionFactoryType, loader);
        int queryEntriesCleared = clearQueryInterpretationCache(sessionFactory);
        if (cacheEvictInvoked || queryEntriesCleared > 0) {
            HotReloadLog.info("[spring] Hibernate cache cleanup applied for JPA class(es) " + classNames(jpaClasses)
                    + ": cacheEvictInvoked=" + cacheEvictInvoked
                    + ", queryCacheEntriesCleared=" + queryEntriesCleared
                    + " (entity structure/mapping changes trigger Fast Restart)");
        } else {
            HotReloadLog.debug("[spring] Hibernate cache cleanup found nothing to clear for "
                    + classNames(jpaClasses));
        }
    }

    private static boolean isClosed(Object sessionFactory, Class<?> sessionFactoryType) {
        try {
            Method isClosed = sessionFactoryType.getMethod("isClosed");
            Object closed = SpringFieldSupport.invokeForValue(sessionFactory, isClosed);
            return Boolean.TRUE.equals(closed);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 清理 Hibernate 二级缓存 / 自然 ID / 集合 / 查询结果区域缓存（{@code CacheImplementor} 公开 API）。
     */
    private static boolean evictSecondLevelAndQueryResultCaches(Object sessionFactory,
                                                                Class<?> sessionFactoryType,
                                                                ClassLoader loader) {
        Object cache;
        try {
            Method getCache = sessionFactoryType.getMethod("getCache");
            cache = SpringFieldSupport.invokeForValue(sessionFactory, getCache);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] Hibernate SessionFactory.getCache unavailable: " + t);
            return false;
        }
        if (cache == null) {
            return false;
        }
        Class<?> cacheApi = loadClass(HIBERNATE_CACHE_IMPLEMENTOR, loader);
        if (cacheApi == null || !cacheApi.isInstance(cache)) {
            Class<?> fallbackApi = loadClass(HIBERNATE_CACHE, loader);
            cacheApi = fallbackApi != null && fallbackApi.isInstance(cache) ? fallbackApi : null;
        }
        if (cacheApi != null) {
            if (invokeCacheEvict(cache, cacheApi, "evictAllRegions")
                    || invokeCacheEvict(cache, cacheApi, "evictAll")) {
                return true;
            }
            boolean any = false;
            for (String methodName : CACHE_EVICT_FALLBACK_METHODS) {
                any |= invokeCacheEvict(cache, cacheApi, methodName);
            }
            if (any) {
                return true;
            }
        }
        // 接口不可用时的兜底：直接按运行期类查找公开无参方法
        for (String methodName : new String[]{"evictAllRegions", "evictAll"}) {
            try {
                Method method = cache.getClass().getMethod(methodName);
                if (SpringFieldSupport.invokeQuietly(cache, method)) {
                    return true;
                }
            } catch (Throwable ignored) {
                // ignore
            }
        }
        return false;
    }

    private static boolean invokeCacheEvict(Object cache, Class<?> cacheApi, String methodName) {
        try {
            Method method = cacheApi.getMethod(methodName);
            return SpringFieldSupport.invokeQuietly(cache, method);
        } catch (Throwable notAvailableOrFailed) {
            return false;
        }
    }

    /**
     * 清理 Hibernate 查询解释/查询计划缓存：{@code SessionFactoryImplementor#getQueryEngine()}
     * → {@code QueryEngine#getInterpretationCache()} → 清空内部缓存 Map；返回清理的条目总数。
     */
    private static int clearQueryInterpretationCache(Object sessionFactory) {
        Object queryEngine = invokePublicNoArg(sessionFactory, "getQueryEngine");
        if (queryEngine == null) {
            return 0;
        }
        Object interpretationCache = invokePublicNoArg(queryEngine, "getInterpretationCache");
        if (interpretationCache == null) {
            interpretationCache = SpringFieldSupport.readField(queryEngine, "interpretationCache");
        }
        if (interpretationCache == null) {
            return 0;
        }
        int cleared = 0;
        for (String fieldName : QUERY_INTERPRETATION_CACHE_FIELDS) {
            cleared += clearMapFieldAndCount(interpretationCache, fieldName);
        }
        return cleared;
    }

    private static int clearMapFieldAndCount(Object target, String fieldName) {
        Object value = SpringFieldSupport.readField(target, fieldName);
        if (!(value instanceof Map<?, ?> map)) {
            return 0;
        }
        try {
            int size = map.size();
            if (size > 0) {
                map.clear();
            }
            return size;
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot clear Hibernate query cache field " + fieldName + ": " + t);
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // 反射辅助
    // ------------------------------------------------------------------

    private static void addBeanNamesForType(ConfigurableListableBeanFactory factory,
                                            Class<?> type,
                                            Set<String> names) {
        if (factory == null || type == null) {
            return;
        }
        try {
            String[] found = factory.getBeanNamesForType(type, true, false);
            if (found != null) {
                Collections.addAll(names, found);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot query beans of type " + type.getName() + ": " + t);
        }
    }

    private static String stripAmpersand(String beanName) {
        return beanName != null && beanName.startsWith("&") ? beanName.substring(1) : beanName;
    }

    private static Method findPublicNoArgMethod(Class<?> type, String methodName) {
        if (type == null || methodName == null) {
            return null;
        }
        try {
            Method method = type.getMethod(methodName);
            return method.getParameterCount() == 0 ? method : null;
        } catch (Throwable notPresent) {
            return null;
        }
    }

    private static Object invokePublicNoArg(Object target, String methodName) {
        if (target == null) {
            return null;
        }
        Method method = findPublicNoArgMethod(target.getClass(), methodName);
        if (method == null) {
            return null;
        }
        return SpringFieldSupport.invokeForValue(target, method);
    }

    private static ClassLoader resolveLoader(ConfigurableApplicationContext context,
                                             ConfigurableListableBeanFactory factory) {
        try {
            ClassLoader loader = context.getClassLoader();
            if (loader != null) {
                return loader;
            }
        } catch (Throwable ignored) {
            // 尝试 BeanFactory 类加载器
        }
        try {
            ClassLoader loader = factory.getBeanClassLoader();
            if (loader != null) {
                return loader;
            }
        } catch (Throwable ignored) {
            // 回退 TCCL
        }
        ClassLoader tccl = Thread.currentThread().getContextClassLoader();
        return tccl != null ? tccl : SpringHibernateRefresher.class.getClassLoader();
    }

    private static Class<?> loadClass(String name, ClassLoader loader) {
        try {
            ClassLoader effective = loader != null ? loader : SpringHibernateRefresher.class.getClassLoader();
            return Class.forName(name, false, effective);
        } catch (Throwable notPresent) {
            return null;
        }
    }

    private static String classNames(Collection<Class<?>> classes) {
        List<String> names = new ArrayList<>();
        if (classes != null) {
            for (Class<?> cls : classes) {
                if (cls != null) {
                    names.add(cls.getName());
                }
            }
        }
        return names.toString();
    }

    private static String safeClassName(Object target) {
        try {
            return target == null ? "null" : target.getClass().getName();
        } catch (Throwable t) {
            return "?";
        }
    }
}
