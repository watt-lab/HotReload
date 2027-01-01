package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.AbstractResourceBasedMessageSource;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.Set;

/**
 * Spring 内部缓存清理器：类重定义后清理各类「按 Class/Method 缓存一次、运行期不刷新」的元数据，
 * 使新增/修改的注解即时生效；资源变更后清理 MessageSource / ResourceBundle 缓存。
 *
 * <p>覆盖能力（目标为 Spring Framework 7 / Spring Security 7 / Hibernate Validator 9 的真实字段布局）：</p>
 * <ul>
 *     <li>AutowiredAnnotationBeanPostProcessor 的注入点缓存（仅移除变更类对应条目）</li>
 *     <li>@Transactional 的 AbstractFallbackTransactionAttributeSource.attributeCache</li>
 *     <li>@Cacheable/@CacheEvict/@CachePut 的 CacheAspectSupport.metadataCache</li>
 *     <li>@Async 的 AsyncExecutionAspectSupport.executors</li>
 *     <li>@Aspect 的 BeanFactoryAspectJAdvisorsBuilder.advisorsCache / aspectFactoryCache</li>
 *     <li>Spring Security 方法安全的 cachedAttributes / cachedManagers / cachedAuthorities</li>
 *     <li>@ExceptionHandler / @InitBinder / @ModelAttribute 的按类缓存</li>
 *     <li>Spring MVC 方法参数解析的 argumentResolverCache / namedValueInfoCache</li>
 *     <li>Hibernate Validator 的 BeanMetaDataManagerImpl.beanMetaDataCache（识别 jakarta.validation.Validator）</li>
 *     <li>@Cacheable/@CacheEvict 对应的 CacheManager 缓存</li>
 *     <li>MessageSource 与 JDK ResourceBundle 双层缓存（类重定义与资源变更两条路径）</li>
 * </ul>
 *
 * <p>所有可选依赖（Spring Security / Hibernate Validator 等）都通过类名反射定位，缺失时安静跳过；
 * 单项清理失败被隔离并记录 debug 日志。</p>
 */
final class SpringCacheRefresher {

    private static final String AUTOWIRED_BPP =
            "org.springframework.beans.factory.annotation.AutowiredAnnotationBeanPostProcessor";
    private static final String TRANSACTION_INTERCEPTOR =
            "org.springframework.transaction.interceptor.TransactionInterceptor";
    private static final String TRANSACTION_ATTRIBUTE_SOURCE =
            "org.springframework.transaction.interceptor.AbstractFallbackTransactionAttributeSource";
    private static final String CACHE_ASPECT_SUPPORT =
            "org.springframework.cache.interceptor.CacheAspectSupport";
    private static final String ASYNC_BPP =
            "org.springframework.scheduling.annotation.AsyncAnnotationBeanPostProcessor";
    private static final String ASPECT_PROXY_CREATOR =
            "org.springframework.aop.aspectj.annotation.AnnotationAwareAspectJAutoProxyCreator";
    private static final String ASYNC_EXECUTION_SUPPORT =
            "org.springframework.aop.interceptor.AsyncExecutionAspectSupport";
    private static final String MESSAGE_SOURCE = "org.springframework.context.MessageSource";
    private static final String JAKARTA_VALIDATOR = "jakarta.validation.Validator";
    private static final String HIBERNATE_VALIDATOR_IMPL =
            "org.hibernate.validator.internal.engine.ValidatorImpl";
    private static final String EXCEPTION_HANDLER_RESOLVER =
            "org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver";
    private static final String REQUEST_MAPPING_ADAPTER =
            "org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter";
    private static final String HANDLER_EXCEPTION_RESOLVER =
            "org.springframework.web.servlet.HandlerExceptionResolver";
    private static final String ARGUMENT_RESOLVER_COMPOSITE =
            "org.springframework.web.method.support.HandlerMethodArgumentResolverComposite";
    private static final String NAMED_VALUE_ARGUMENT_RESOLVER =
            "org.springframework.web.method.annotation.AbstractNamedValueMethodArgumentResolver";
    private static final String[] MVC_ARGUMENT_CACHE_FIELDS = {
            "argumentResolverCache",
            "namedValueInfoCache"
    };
    private static final String[] MVC_CACHE_TRAVERSAL_PREFIXES = {
            "org.springframework.web.method.",
            "org.springframework.web.bind.",
            "org.springframework.web.servlet.mvc.method.",
            "org.springframework.web.servlet.mvc.condition.",
            "org.springframework.web.servlet.handler.",
            "org.springframework.web.servlet.support."
    };
    private static final int MVC_CACHE_TRAVERSAL_MAX_DEPTH = 10;
    private static final String[] SECURITY_TYPE_PREFIXES = {
            "org.springframework.security.authorization.",
            "org.springframework.security.access.",
            "org.springframework.security.config.annotation.method."
    };
    private static final String[] SECURITY_CACHE_HOLDER_TYPES = {
            "org.springframework.security.authorization.method.PreAuthorizeAuthorizationManager",
            "org.springframework.security.authorization.method.PostAuthorizeAuthorizationManager",
            "org.springframework.security.authorization.method.PreFilterAuthorizationMethodInterceptor",
            "org.springframework.security.authorization.method.PostFilterAuthorizationMethodInterceptor",
            "org.springframework.security.authorization.method.AuthorizationManagerBeforeMethodInterceptor",
            "org.springframework.security.authorization.method.AuthorizationManagerAfterMethodInterceptor",
            "org.springframework.security.authorization.method.Jsr250AuthorizationManager",
            "org.springframework.security.authorization.method.SecuredAuthorizationManager",
            "org.springframework.security.authorization.method.AuthorizationAdvisor"
    };

    private SpringCacheRefresher() {
    }

    /**
     * 类重定义后清理所有上下文里的 Spring 内部缓存，并清空受影响 Bean 对应的缓存数据。
     */
    static void refreshForClasses(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        Set<String> classNames = SpringFieldSupport.changedClassNames(classes);
        for (ConfigurableApplicationContext context : SpringContextRegistry.activeContexts()) {
            try {
                ConfigurableListableBeanFactory factory = context.getBeanFactory();
                Set<String> affectedBeanNames = new LinkedHashSet<>();
                try {
                    affectedBeanNames.addAll(SpringFieldSupport.matchBeanNames(factory, classes));
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] bean name matching skipped: " + t);
                }
                isolate("autowired injection cache",
                        () -> clearAutowiredInjectionCache(factory, classNames, affectedBeanNames));
                isolate("transaction attribute cache", () -> clearTransactionCache(factory));
                isolate("cache operation metadata cache", () -> clearCacheOperationCache(factory));
                isolate("async executor cache", () -> clearAsyncCache(factory));
                isolate("aspect advisor cache", () -> clearAspectAdvisorCache(factory));
                isolate("security metadata cache", () -> clearSecurityMetadataCache(factory));
                isolate("exception handler cache", () -> clearExceptionHandlerCache(factory));
                isolate("init binder / model attribute cache", () -> clearInitBinderModelAttributeCache(factory));
                isolate("mvc argument resolver cache", () -> clearMvcArgumentResolverCache(factory));
                isolate("validator metadata cache", () -> clearValidatorMetadataCache(factory, classNames));
                isolate("cache manager caches", () -> clearCacheManagerCaches(factory, classNames));
                isolate("message source cache", () -> clearMessageSourceCache(context));
                isolate("resource bundle cache", () -> clearResourceBundleCache(context));
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] cache refresh failed for " + safeName(context) + ": " + t, t);
            }
        }
    }

    /**
     * 资源变更事件入口：当变更文件为 properties 消息资源时，清理活动上下文的 MessageSource
     * 与 JDK ResourceBundle 缓存，使新文案立即生效（无需先发生类重定义）。
     */
    static void refreshMessageResources(Collection<Path> paths) {
        List<Path> propertiesPaths = new ArrayList<>();
        if (paths != null) {
            for (Path path : paths) {
                if (isPropertiesFile(path)) {
                    propertiesPaths.add(path);
                }
            }
        }
        if (propertiesPaths.isEmpty()) {
            return;
        }
        List<ConfigurableApplicationContext> contexts = SpringContextRegistry.activeContexts();
        if (contexts.isEmpty()) {
            return;
        }
        boolean matchedConfiguredBasename = false;
        for (ConfigurableApplicationContext context : contexts) {
            try {
                matchedConfiguredBasename |= clearMatchingMessageSources(context, propertiesPaths);
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] message resource refresh skipped for " + safeName(context) + ": " + t);
            }
        }
        for (ConfigurableApplicationContext context : contexts) {
            try {
                // 无法判定资源归属任何 MessageSource basename 时，保守清理所有上下文的 MessageSource 缓存
                if (!matchedConfiguredBasename) {
                    clearAllMessageSources(context);
                }
                clearResourceBundleCache(context);
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] ResourceBundle cache clear skipped for " + safeName(context) + ": " + t);
            }
        }
    }

    private static void isolate(String item, Runnable step) {
        try {
            step.run();
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cache cleanup skipped (" + item + "): " + t);
        }
    }

    // ------------------------------------------------------------------
    // 1. AutowiredAnnotationBeanPostProcessor 注入点缓存
    // ------------------------------------------------------------------

    private static void clearAutowiredInjectionCache(ConfigurableListableBeanFactory factory,
                                                     Set<String> classNames, Set<String> affectedBeanNames) {
        for (String beanName : SpringFieldSupport.findBeansOfType(factory, AUTOWIRED_BPP)) {
            try {
                Object processor = factory.getBean(beanName);
                Object cache = SpringFieldSupport.readField(processor, "injectionMetadataCache");
                if (!(cache instanceof Map<?, ?> map)) {
                    continue;
                }
                int before = map.size();
                List<Object> keysToRemove = new ArrayList<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (shouldRemoveInjectionEntry(entry.getKey(), entry.getValue(), classNames, affectedBeanNames)) {
                        keysToRemove.add(entry.getKey());
                    }
                }
                for (Object key : keysToRemove) {
                    try {
                        map.remove(key);
                    } catch (Throwable ignored) {
                        // ConcurrentHashMap.remove 正常不会失败；忽略并发竞争
                    }
                }
                if (map.size() != before) {
                    HotReloadLog.debug("[spring] removed " + (before - map.size())
                            + " AutowiredAnnotationBeanPostProcessor injection cache entries for " + beanName);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] injection cache clear skipped for " + beanName + ": " + t);
            }
        }
    }

    private static boolean shouldRemoveInjectionEntry(Object key, Object value, Set<String> classNames,
                                                      Set<String> affectedBeanNames) {
        if (key instanceof Class<?> cls && SpringFieldSupport.matchesClassName(cls.getName(), classNames)) {
            return true;
        }
        if (key instanceof String keyText) {
            if (affectedBeanNames.contains(keyText)
                    || classNames.contains(keyText)
                    || SpringFieldSupport.matchesClassName(keyText, classNames)) {
                return true;
            }
        }
        // Spring 7 的缓存键为 beanName，值 InjectionMetadata 的 targetClass 指向被扫描的 Bean 类
        Object targetClass = value == null ? null : SpringFieldSupport.readField(value, "targetClass");
        return targetClass instanceof Class<?> cls
                && SpringFieldSupport.matchesClassName(cls.getName(), classNames);
    }

    // ------------------------------------------------------------------
    // 2. @Transactional 方法级缓存
    // ------------------------------------------------------------------

    private static void clearTransactionCache(ConfigurableListableBeanFactory factory) {
        for (String beanName : SpringFieldSupport.findBeansOfType(factory, TRANSACTION_INTERCEPTOR)) {
            try {
                Object interceptor = factory.getBean(beanName);
                Object source = SpringFieldSupport.readField(interceptor, "transactionAttributeSource");
                if (clearTransactionAttributeSource(source)) {
                    HotReloadLog.debug("[spring] cleared transaction attribute cache for " + beanName);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] transaction cache clear skipped for " + beanName + ": " + t);
            }
        }
        for (String beanName : SpringFieldSupport.findBeansOfType(factory, TRANSACTION_ATTRIBUTE_SOURCE)) {
            try {
                Object source = factory.getBean(beanName);
                if (clearTransactionAttributeSource(source)) {
                    HotReloadLog.debug("[spring] cleared transaction attribute cache for " + beanName);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] transaction cache clear skipped for " + beanName + ": " + t);
            }
        }
        // Spring 7 中 TransactionAttributeSourcePointcut 已无静态缓存字段，保留可选尝试作为旧版本 no-op
        clearStaticCacheField("org.springframework.transaction.interceptor.TransactionAttributeSourcePointcut",
                "transactionAttributeCache");
    }

    private static boolean clearTransactionAttributeSource(Object source) {
        if (source == null) {
            return false;
        }
        boolean cleared = SpringFieldSupport.clearMapField(source, "attributeCache");
        Object nestedSources = SpringFieldSupport.readField(source, "transactionAttributeSources");
        if (nestedSources instanceof Object[] array) {
            for (Object item : array) {
                cleared |= clearTransactionAttributeSource(item);
            }
        } else if (nestedSources instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                cleared |= clearTransactionAttributeSource(item);
            }
        }
        return cleared;
    }

    // ------------------------------------------------------------------
    // 3. @Cacheable / @CacheEvict 方法级缓存
    // ------------------------------------------------------------------

    private static void clearCacheOperationCache(ConfigurableListableBeanFactory factory) {
        for (String beanName : SpringFieldSupport.findBeansOfType(factory, CACHE_ASPECT_SUPPORT)) {
            try {
                Object support = factory.getBean(beanName);
                if (SpringFieldSupport.clearMapField(support, "metadataCache")) {
                    HotReloadLog.debug("[spring] cleared CacheAspectSupport.metadataCache for " + beanName);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cache operation cache clear skipped for " + beanName + ": " + t);
            }
        }
    }

    // ------------------------------------------------------------------
    // 4. @Async 方法级缓存
    // ------------------------------------------------------------------

    private static void clearAsyncCache(ConfigurableListableBeanFactory factory) {
        for (String beanName : SpringFieldSupport.findBeansOfType(factory, ASYNC_BPP)) {
            try {
                Object processor = factory.getBean(beanName);
                Object advisor = SpringFieldSupport.readField(processor, "advisor");
                if (advisor != null) {
                    Object advice = SpringFieldSupport.readField(advisor, "advice");
                    if (clearAsyncExecutors(advice)) {
                        HotReloadLog.debug("[spring] cleared async executor cache via " + beanName);
                    }
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] async cache clear skipped for " + beanName + ": " + t);
            }
        }
        // 兜底：遍历已实例化单例的 Advised 代理 advisor 链
        for (String singletonName : factory.getSingletonNames()) {
            try {
                Object singleton = factory.getSingleton(singletonName);
                if (!(singleton instanceof Advised advised)) {
                    continue;
                }
                for (Advisor advisor : advised.getAdvisors()) {
                    if (advisor == null) {
                        continue;
                    }
                    clearAsyncExecutors(advisor.getAdvice());
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] async cache clear skipped for proxy " + singletonName + ": " + t);
            }
        }
    }

    private static boolean clearAsyncExecutors(Object advice) {
        if (advice == null || !hasTypeInHierarchy(advice.getClass(), ASYNC_EXECUTION_SUPPORT)) {
            return false;
        }
        return SpringFieldSupport.clearMapField(advice, "executors");
    }

    // ------------------------------------------------------------------
    // 5. @Aspect 切面 advisor 缓存
    // ------------------------------------------------------------------

    private static void clearAspectAdvisorCache(ConfigurableListableBeanFactory factory) {
        for (String creatorName : SpringFieldSupport.findBeansOfType(factory, ASPECT_PROXY_CREATOR)) {
            try {
                Object creator = factory.getBean(creatorName);
                Object builder = SpringFieldSupport.readField(creator, "aspectJAdvisorsBuilder");
                if (builder == null) {
                    continue;
                }
                // 只重置索引 aspectBeanNames（volatile），让下一次 buildAspectJAdvisors() 全量重扫并覆盖
                // advisorsCache / aspectFactoryCache。不能直接清空这两个缓存 Map：
                // Spring 7 中 singleton aspect 的 advisors 只写入 advisorsCache、prototype 只写入
                // aspectFactoryCache，而 buildAspectJAdvisors() 在 aspectBeanNames 非空时跳过重建，
                // 随后遍历旧索引时从两个空 Map 都取不到 factory，会触发
                // Assert.state(factory != null, "Factory must not be null")，导致该上下文之后所有 Bean
                // 创建失败且不可自愈（只能重启）。重置 volatile 索引还能避免清空 Map 期间的并发读不一致。
                if (SpringFieldSupport.writeField(builder, "aspectBeanNames", null)) {
                    HotReloadLog.debug("[spring] invalidated AspectJ advisor cache index for " + creatorName);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] aspect advisor cache clear skipped for " + creatorName + ": " + t);
            }
        }
    }

    // ------------------------------------------------------------------
    // 6. Spring Security 方法安全元数据缓存
    // ------------------------------------------------------------------

    private static void clearSecurityMetadataCache(ConfigurableListableBeanFactory factory) {
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (String typeName : SECURITY_CACHE_HOLDER_TYPES) {
            for (String beanName : SpringFieldSupport.findBeansOfType(factory, typeName)) {
                try {
                    clearSecurityCacheObject(factory.getBean(beanName), visited);
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] security cache clear skipped for " + beanName + ": " + t);
                }
            }
        }
        for (String singletonName : factory.getSingletonNames()) {
            try {
                Object singleton = factory.getSingleton(singletonName);
                if (singleton == null) {
                    continue;
                }
                if (isSecurityType(singleton.getClass())) {
                    clearSecurityCacheObject(singleton, visited);
                }
                if (singleton instanceof Advised advised) {
                    for (Advisor advisor : advised.getAdvisors()) {
                        if (advisor == null) {
                            continue;
                        }
                        clearSecurityCacheObject(advisor, visited);
                        clearSecurityCacheObject(advisor.getAdvice(), visited);
                    }
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] security cache scan skipped for " + singletonName + ": " + t);
            }
        }
    }

    private static boolean clearSecurityCacheObject(Object target, Set<Object> visited) {
        if (target == null || !visited.add(target) || !isSecurityType(target.getClass())) {
            return false;
        }
        boolean cleared = false;
        cleared |= SpringFieldSupport.clearMapField(target, "cachedAttributes");
        cleared |= SpringFieldSupport.clearMapField(target, "cachedManagers");
        cleared |= SpringFieldSupport.clearMapField(target, "cachedAuthorities");
        // registry 可能是包级私有内部类（甚至测试桩），直接按字段值清其缓存字段
        Object registry = SpringFieldSupport.readField(target, "registry");
        if (registry != null) {
            cleared |= clearRegistryCaches(registry, visited);
        }
        // 沿安全对象的字段对象图继续查找：authorizationManager / AdvisorWrapper.advisor /
        // DeferringMethodInterceptor.delegate(SingletonSupplier.singletonInstance) / advisors 列表等
        cleared |= clearSecurityNestedFields(target, visited);
        if (cleared) {
            HotReloadLog.debug("[spring] cleared security metadata cache on " + target.getClass().getName());
        }
        return cleared;
    }

    private static boolean clearSecurityNestedFields(Object target, Set<Object> visited) {
        boolean cleared = false;
        for (Class<?> type = target.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                try {
                    if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                        continue;
                    }
                    field.setAccessible(true);
                    cleared |= clearSecurityNestedValue(field.get(target), visited);
                } catch (Throwable ignored) {
                    // 单个字段访问失败不影响其余字段
                }
            }
        }
        return cleared;
    }

    private static boolean clearSecurityNestedValue(Object value, Set<Object> visited) {
        if (value == null) {
            return false;
        }
        if (isSecurityType(value.getClass())) {
            return clearSecurityCacheObject(value, visited);
        }
        boolean cleared = false;
        if (value instanceof Iterable<?> iterable) {
            for (Object item : iterable) {
                cleared |= clearSecurityNestedValue(item, visited);
            }
            return cleared;
        }
        if (value instanceof Object[] array) {
            for (Object item : array) {
                cleared |= clearSecurityNestedValue(item, visited);
            }
            return cleared;
        }
        // Spring Security 7 的 DeferringMethodInterceptor 用 SingletonSupplier 延迟解析真实拦截器；
        // 只读取已缓存的 singletonInstance，避免触发未使用的 Bean 初始化
        if ("org.springframework.util.function.SingletonSupplier".equals(value.getClass().getName())) {
            Object instance = SpringFieldSupport.readField(value, "singletonInstance");
            if (instance != null) {
                cleared |= clearSecurityNestedValue(instance, visited);
            }
        }
        return cleared;
    }

    private static boolean clearRegistryCaches(Object registry, Set<Object> visited) {
        if (registry == null || !visited.add(registry)) {
            return false;
        }
        boolean cleared = SpringFieldSupport.clearMapField(registry, "cachedAttributes");
        cleared |= SpringFieldSupport.clearMapField(registry, "cachedManagers");
        if (cleared) {
            HotReloadLog.debug("[spring] cleared security registry cache on " + registry.getClass().getName());
        }
        return cleared;
    }

    // ------------------------------------------------------------------
    // 7. @ExceptionHandler / @InitBinder / @ModelAttribute 按类缓存
    // ------------------------------------------------------------------

    private static void clearExceptionHandlerCache(ConfigurableListableBeanFactory factory) {
        for (String name : SpringFieldSupport.findBeansOfType(factory, EXCEPTION_HANDLER_RESOLVER)) {
            try {
                Object resolver = factory.getBean(name);
                // 只清按 Controller 类懒加载的 exceptionHandlerCache；exceptionHandlerAdviceCache 启动后一次性填充，清空不会重建
                if (SpringFieldSupport.clearMapField(resolver, "exceptionHandlerCache")) {
                    HotReloadLog.debug("[spring] cleared ExceptionHandler cache for " + name);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] exception handler cache clear skipped for " + name + ": " + t);
            }
        }
    }

    private static void clearInitBinderModelAttributeCache(ConfigurableListableBeanFactory factory) {
        for (String name : SpringFieldSupport.findBeansOfType(factory, REQUEST_MAPPING_ADAPTER)) {
            try {
                Object adapter = factory.getBean(name);
                // 只清按 Controller 类懒加载的缓存；*AdviceCache 启动后一次性填充，清空不会自动重建
                boolean initBinder = SpringFieldSupport.clearMapField(adapter, "initBinderCache");
                boolean modelAttribute = SpringFieldSupport.clearMapField(adapter, "modelAttributeCache");
                if (initBinder || modelAttribute) {
                    HotReloadLog.debug("[spring] cleared InitBinder/ModelAttribute cache for " + name);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] init binder/model attribute cache clear skipped for " + name + ": " + t);
            }
        }
    }

    // ------------------------------------------------------------------
    // 8. Hibernate Validator 校验元数据缓存
    // ------------------------------------------------------------------

    private static void clearValidatorMetadataCache(ConfigurableListableBeanFactory factory, Set<String> classNames) {
        Set<String> beanNames = new LinkedHashSet<>();
        Collections.addAll(beanNames, SpringFieldSupport.findBeansOfType(factory, JAKARTA_VALIDATOR));
        Collections.addAll(beanNames, SpringFieldSupport.findBeansOfType(factory, HIBERNATE_VALIDATOR_IMPL));
        try {
            Class<?> implClass = Class.forName(HIBERNATE_VALIDATOR_IMPL, false, factory.getBeanClassLoader());
            for (String name : factory.getBeanDefinitionNames()) {
                try {
                    Class<?> type = factory.getType(name, false);
                    if (type != null && implClass.isAssignableFrom(type)) {
                        beanNames.add(name);
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        } catch (Throwable noHibernateValidator) {
            HotReloadLog.debug("[spring] Hibernate Validator is not on the classpath, validator cache clear skipped");
        }
        for (String name : beanNames) {
            try {
                Object validator = factory.getBean(name);
                int removed = clearValidatorBeanMetadata(validator, classNames);
                if (removed > 0) {
                    HotReloadLog.debug("[spring] removed validator metadata for " + removed
                            + " class(es) from " + name);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] validator metadata cache clear skipped for " + name + ": " + t);
            }
        }
    }

    private static int clearValidatorBeanMetadata(Object validator, Set<String> classNames) {
        if (validator == null) {
            return 0;
        }
        int removed = 0;
        // LocalValidatorFactoryBean / SpringValidatorAdapter 委托的 jakarta.validation.Validator（ValidatorImpl）
        Object targetValidator = SpringFieldSupport.readField(validator, "targetValidator");
        if (targetValidator != null && targetValidator != validator) {
            removed += clearValidatorBeanMetadata(targetValidator, classNames);
        }
        // ValidatorImpl.beanMetaDataManager -> BeanMetaDataManagerImpl.beanMetaDataCache
        Object manager = SpringFieldSupport.readField(validator, "beanMetaDataManager");
        if (manager != null) {
            Object cache = SpringFieldSupport.readField(manager, "beanMetaDataCache");
            if (cache instanceof Map<?, ?> map) {
                List<Object> keysToRemove = new ArrayList<>();
                for (Object key : map.keySet()) {
                    if (key instanceof Class<?> cls
                            && SpringFieldSupport.matchesClassName(cls.getName(), classNames)) {
                        keysToRemove.add(key);
                    }
                }
                for (Object key : keysToRemove) {
                    try {
                        map.remove(key);
                        removed++;
                    } catch (Throwable ignored) {
                        // ignore
                    }
                }
            }
        }
        return removed;
    }

    // ------------------------------------------------------------------
    // 9. @Cacheable/@CacheEvict 类缓存（清空 CacheManager 缓存）
    // ------------------------------------------------------------------

    private static void clearCacheManagerCaches(ConfigurableListableBeanFactory factory, Set<String> classNames) {
        Set<String> affectedBeans = new LinkedHashSet<>();
        for (String beanName : factory.getBeanDefinitionNames()) {
            String beanClassName = null;
            try {
                beanClassName = factory.getBeanDefinition(beanName).getBeanClassName();
            } catch (Throwable ignored) {
                // ignore
            }
            if (beanClassName != null && classNames.contains(beanClassName)) {
                affectedBeans.add(beanName);
            }
        }
        if (affectedBeans.isEmpty()) {
            return;
        }
        Set<String> cacheNames = new LinkedHashSet<>();
        for (String beanName : affectedBeans) {
            try {
                Class<?> type = factory.getType(beanName, false);
                if (type == null) {
                    continue;
                }
                for (Method method : type.getDeclaredMethods()) {
                    for (String annotation : new String[]{
                            "org.springframework.cache.annotation.Cacheable",
                            "org.springframework.cache.annotation.CacheEvict",
                            "org.springframework.cache.annotation.CachePut"}) {
                        collectCacheNames(method, annotation, cacheNames);
                    }
                }
            } catch (Throwable ignored) {
                // ignore
            }
        }
        if (!cacheNames.isEmpty()) {
            for (String managerName : SpringFieldSupport.findBeansOfType(factory,
                    "org.springframework.cache.CacheManager")) {
                try {
                    Object cacheManager = factory.getBean(managerName);
                    Method getCache = cacheManager.getClass().getMethod("getCache", String.class);
                    for (String cacheName : cacheNames) {
                        try {
                            Object cache = getCache.invoke(cacheManager, cacheName);
                            if (cache != null) {
                                Method clear = cache.getClass().getMethod("clear");
                                clear.invoke(cache);
                            }
                        } catch (Throwable ignored) {
                            // 该缓存不存在，忽略
                        }
                    }
                    HotReloadLog.debug("[spring] cleared CacheManager caches: " + cacheNames + " (" + managerName + ")");
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] CacheManager clear skipped for " + managerName + ": " + t);
                }
            }
        }
    }

    private static void collectCacheNames(Method method, String annotationClassName, Set<String> cacheNames) {
        for (java.lang.annotation.Annotation annotation : method.getAnnotations()) {
            if (!annotation.annotationType().getName().equals(annotationClassName)) {
                continue;
            }
            try {
                Method valueMethod = annotation.annotationType().getMethod("value");
                Object value = valueMethod.invoke(annotation);
                if (value instanceof String[] names) {
                    for (String n : names) {
                        if (!n.isBlank()) {
                            cacheNames.add(n.trim());
                        }
                    }
                }
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    // ------------------------------------------------------------------
    // 10. MessageSource 与 JDK ResourceBundle 双层缓存
    // ------------------------------------------------------------------

    private static void clearMessageSourceCache(ConfigurableApplicationContext context) {
        try {
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            for (String beanName : SpringFieldSupport.findBeansOfType(factory, MESSAGE_SOURCE)) {
                try {
                    Object bean = factory.getBean(beanName);
                    if (bean instanceof AbstractResourceBasedMessageSource source) {
                        clearMessageSourceBean(source);
                    }
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] message source cache clear skipped for " + beanName + ": " + t);
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] message source cache clear skipped: " + t);
        }
    }

    private static boolean clearMatchingMessageSources(ConfigurableApplicationContext context, List<Path> paths) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        boolean matched = false;
        for (String beanName : SpringFieldSupport.findBeansOfType(factory, MESSAGE_SOURCE)) {
            try {
                Object bean = factory.getBean(beanName);
                if (!(bean instanceof AbstractResourceBasedMessageSource source)) {
                    continue;
                }
                if (messageSourceMatchesAnyPath(source, paths)) {
                    matched = true;
                    clearMessageSourceBean(source);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] message source match skipped for " + beanName + ": " + t);
            }
        }
        return matched;
    }

    private static void clearAllMessageSources(ConfigurableApplicationContext context) {
        try {
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            for (String beanName : SpringFieldSupport.findBeansOfType(factory, MESSAGE_SOURCE)) {
                try {
                    Object bean = factory.getBean(beanName);
                    if (bean instanceof AbstractResourceBasedMessageSource source) {
                        clearMessageSourceBean(source);
                    }
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] message source cache clear skipped for " + beanName + ": " + t);
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] message source cache clear skipped: " + t);
        }
    }

    private static boolean messageSourceMatchesAnyPath(AbstractResourceBasedMessageSource source, List<Path> paths) {
        Set<String> basenames;
        try {
            basenames = source.getBasenameSet();
        } catch (Throwable t) {
            basenames = Collections.emptySet();
        }
        for (Path path : paths) {
            if (isDefaultMessageFile(path)) {
                return true;
            }
            if (basenames != null && !basenames.isEmpty() && basenameMatchesAny(basenames, path)) {
                return true;
            }
        }
        return false;
    }

    private static boolean clearMessageSourceBean(AbstractResourceBasedMessageSource source) {
        boolean cleared = false;
        if (source instanceof ReloadableResourceBundleMessageSource reloadable) {
            try {
                reloadable.clearCache();
                cleared = true;
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] ReloadableResourceBundleMessageSource.clearCache failed: " + t);
            }
        }
        // ResourceBundleMessageSource 的真实缓存字段（private final，声明在子类）
        cleared |= SpringFieldSupport.clearMapField(source, "cachedResourceBundles");
        cleared |= SpringFieldSupport.clearMapField(source, "cachedBundleMessageFormats");
        // ReloadableResourceBundleMessageSource 的真实缓存字段（private final，clearCache 之外的兜底）
        cleared |= SpringFieldSupport.clearMapField(source, "cachedFilenames");
        cleared |= SpringFieldSupport.clearMapField(source, "cachedProperties");
        cleared |= SpringFieldSupport.clearMapField(source, "cachedMergedProperties");
        Object customLocaleProperties = SpringFieldSupport.readField(source, "customLocaleProperties");
        if (customLocaleProperties != null) {
            Method clear = SpringFieldSupport.findMethod(customLocaleProperties.getClass(), "clear");
            cleared |= SpringFieldSupport.invokeQuietly(customLocaleProperties, clear);
        }
        if (cleared) {
            HotReloadLog.debug("[spring] cleared MessageSource cache for "
                    + safeClassName(source));
        }
        return cleared;
    }

    private static void clearResourceBundleCache(ConfigurableApplicationContext context) {
        try {
            ClassLoader classLoader = context.getClassLoader();
            if (classLoader == null) {
                classLoader = SpringCacheRefresher.class.getClassLoader();
            }
            ResourceBundle.clearCache(classLoader);
            HotReloadLog.debug("[spring] cleared JDK ResourceBundle cache for " + classLoader);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] ResourceBundle cache clear skipped: " + t);
        }
    }

    private static boolean isPropertiesFile(Path path) {
        if (path == null) {
            return false;
        }
        Path fileNamePath = path.getFileName();
        if (fileNamePath == null) {
            return false;
        }
        return fileNamePath.toString().toLowerCase(Locale.ROOT).endsWith(".properties");
    }

    private static boolean isDefaultMessageFile(Path path) {
        String stem = fileStem(path);
        return "messages".equals(stem) || stem.startsWith("messages_");
    }

    private static String fileStem(Path path) {
        Path fileNamePath = path == null ? null : path.getFileName();
        String fileName = fileNamePath == null ? "" : fileNamePath.toString().toLowerCase(Locale.ROOT);
        if (fileName.endsWith(".properties")) {
            fileName = fileName.substring(0, fileName.length() - ".properties".length());
        }
        return fileName;
    }

    private static boolean basenameMatchesAny(Set<String> basenames, Path path) {
        String stem = fileStem(path);
        String absolute = path.toAbsolutePath().normalize().toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        String withoutExtension = absolute.endsWith(".properties")
                ? absolute.substring(0, absolute.length() - ".properties".length()) : absolute;
        for (String basename : basenames) {
            if (basename == null || basename.isBlank()) {
                continue;
            }
            String normalized = normalizeBasename(basename);
            List<String> candidates = new ArrayList<>();
            candidates.add(normalized);
            String dotted = normalized.contains("/") ? normalized : normalized.replace('.', '/');
            if (!dotted.equals(normalized)) {
                candidates.add(dotted);
            }
            for (String candidate : candidates) {
                if (candidate.isEmpty()) {
                    continue;
                }
                if (!candidate.contains("/")) {
                    if (stem.equals(candidate) || stem.startsWith(candidate + "_")) {
                        return true;
                    }
                } else {
                    String relative = candidate.startsWith("/") ? candidate.substring(1) : candidate;
                    if (withoutExtension.equals(relative)
                            || withoutExtension.startsWith(relative + "_")
                            || withoutExtension.endsWith("/" + relative)
                            || withoutExtension.contains("/" + relative + "_")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String normalizeBasename(String basename) {
        String trimmed = basename.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("file:")) {
            try {
                URI uri = URI.create(trimmed);
                if ("file".equalsIgnoreCase(uri.getScheme())) {
                    return Path.of(uri).toAbsolutePath().normalize().toString()
                            .replace('\\', '/').toLowerCase(Locale.ROOT);
                }
            } catch (Throwable ignored) {
                // 退化为字符串归一
            }
            String raw = trimmed.substring("file:".length()).replace('\\', '/').toLowerCase(Locale.ROOT);
            while (raw.startsWith("//")) {
                raw = raw.substring(1);
            }
            if (raw.length() > 3 && raw.charAt(0) == '/' && raw.charAt(2) == ':') {
                raw = raw.substring(1);
            }
            return raw;
        }
        String cleaned = trimmed.replace('\\', '/');
        String cleanedLower = cleaned.toLowerCase(Locale.ROOT);
        for (String prefix : new String[]{"classpath*:", "classpath:", "servletcontext:"}) {
            if (cleanedLower.startsWith(prefix)) {
                cleaned = cleaned.substring(prefix.length());
                break;
            }
        }
        return cleaned.toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------
    // 11. Spring MVC 方法参数解析缓存
    // ------------------------------------------------------------------

    /**
     * 清理 Spring MVC 参数解析的两层缓存：组合解析器的 argumentResolverCache 与
     * 命名值解析器的 namedValueInfoCache。resolver/composite 通常不是独立 Bean，
     * 而是挂载在 RequestMappingHandlerAdapter / ExceptionHandlerExceptionResolver
     * 的字段上，因此按对象图递归查找并清空对应 Map 字段。
     */
    private static void clearMvcArgumentResolverCache(ConfigurableListableBeanFactory factory) {
        Set<String> rootBeanNames = new LinkedHashSet<>();
        Collections.addAll(rootBeanNames, SpringFieldSupport.findBeansOfType(factory, REQUEST_MAPPING_ADAPTER));
        Collections.addAll(rootBeanNames, SpringFieldSupport.findBeansOfType(factory, EXCEPTION_HANDLER_RESOLVER));
        Collections.addAll(rootBeanNames, SpringFieldSupport.findBeansOfType(factory, HANDLER_EXCEPTION_RESOLVER));
        Collections.addAll(rootBeanNames, SpringFieldSupport.findBeansOfType(factory, ARGUMENT_RESOLVER_COMPOSITE));
        Collections.addAll(rootBeanNames, SpringFieldSupport.findBeansOfType(factory, NAMED_VALUE_ARGUMENT_RESOLVER));
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (String beanName : rootBeanNames) {
            try {
                Object bean = factory.getBean(beanName);
                int cleared = clearMvcArgumentCaches(bean, visited, 0);
                if (cleared > 0) {
                    HotReloadLog.debug("[spring] cleared " + cleared
                            + " Spring MVC argument resolver cache entries via " + beanName);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] MVC argument resolver cache clear skipped for "
                        + beanName + ": " + t);
            }
        }
    }

    private static int clearMvcArgumentCaches(Object target, Set<Object> visited, int depth) {
        if (target == null || depth > MVC_CACHE_TRAVERSAL_MAX_DEPTH) {
            return 0;
        }
        Class<?> type = target.getClass();
        if (target instanceof Object[] array) {
            if (!visited.add(target)) {
                return 0;
            }
            int cleared = 0;
            for (Object item : array) {
                cleared += clearMvcArgumentCaches(item, visited, depth + 1);
            }
            return cleared;
        }
        if (type.isArray()) {
            return 0;
        }
        if (target instanceof Iterable<?> iterable) {
            if (!visited.add(target)) {
                return 0;
            }
            int cleared = 0;
            for (Object item : iterable) {
                cleared += clearMvcArgumentCaches(item, visited, depth + 1);
            }
            return cleared;
        }
        if (target instanceof Map<?, ?> || !isMvcCacheTraversalType(type)) {
            return 0;
        }
        if (!visited.add(target)) {
            return 0;
        }
        int cleared = 0;
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                try {
                    if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(target);
                    if (value == null) {
                        continue;
                    }
                    if (isMvcArgumentCacheField(field.getName()) && value instanceof Map<?, ?> map) {
                        int size = map.size();
                        if (size > 0) {
                            map.clear();
                            cleared += size;
                        }
                        continue;
                    }
                    cleared += clearMvcArgumentCaches(value, visited, depth + 1);
                } catch (Throwable ignored) {
                    // 单个字段访问失败不影响其余字段
                }
            }
        }
        return cleared;
    }

    private static boolean isMvcArgumentCacheField(String fieldName) {
        for (String candidate : MVC_ARGUMENT_CACHE_FIELDS) {
            if (candidate.equals(fieldName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isMvcCacheTraversalType(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            if (hasMvcCacheTraversalPrefix(c.getName())) {
                return true;
            }
            for (Class<?> iface : c.getInterfaces()) {
                if (hasMvcCacheTraversalPrefix(iface.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasMvcCacheTraversalPrefix(String className) {
        for (String prefix : MVC_CACHE_TRAVERSAL_PREFIXES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private static boolean hasTypeInHierarchy(Class<?> type, String className) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (className.equals(c.getName())) {
                return true;
            }
            for (Class<?> iface : c.getInterfaces()) {
                if (className.equals(iface.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isSecurityType(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (hasSecurityPrefix(c.getName())) {
                return true;
            }
            for (Class<?> iface : c.getInterfaces()) {
                if (hasSecurityPrefix(iface.getName())) {
                    return true;
                }
                for (Class<?> parent : iface.getInterfaces()) {
                    if (hasSecurityPrefix(parent.getName())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean hasSecurityPrefix(String className) {
        for (String prefix : SECURITY_TYPE_PREFIXES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static void clearStaticCacheField(String className, String fieldName) {
        try {
            Class<?> clazz = Class.forName(className, false, SpringCacheRefresher.class.getClassLoader());
            java.lang.reflect.Field field = SpringFieldSupport.findField(clazz, fieldName);
            if (field == null) {
                return;
            }
            Object cache = field.get(null);
            if (cache instanceof Map<?, ?> map) {
                map.clear();
            }
        } catch (Throwable ignored) {
            // 类或字段不存在（Spring 7 已移除），忽略
        }
    }

    private static String safeClassName(Object target) {
        try {
            return target.getClass().getName();
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String safeName(ConfigurableApplicationContext context) {
        try {
            return context.getDisplayName();
        } catch (Throwable t) {
            return "?";
        }
    }
}
