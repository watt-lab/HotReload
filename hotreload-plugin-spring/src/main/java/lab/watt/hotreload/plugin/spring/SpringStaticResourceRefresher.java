package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.context.ConfigurableApplicationContext;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Spring Web 静态资源缓存清理器：资源变更事件命中静态资源（html / js / css 等）时，
 * 清理活跃 Spring 上下文中 Spring MVC 的静态资源解析 / 转换缓存，使浏览器刷新即可取到新内容。
 *
 * <p>扩展名匹配 {@code .html}/{@code .htm}/{@code .js}/{@code .css}/{@code .png}/{@code .jpg}/
 * {@code .jpeg}/{@code .gif}/{@code .svg}/{@code .ico}/{@code .woff}/{@code .woff2}/{@code .ttf}/
 * {@code .map}（大小写不敏感）。</p>
 *
 * <p>Spring 7.0.9 中静态资源缓存的真实落点：</p>
 * <ul>
 *     <li>{@code ResourceUrlProvider} 自身只维护 handler 映射（{@code handlerMap}），没有内容缓存，
 *     因此不清理它的映射，避免破坏 URL 解析；</li>
 *     <li>{@code CachingResourceResolver} / {@code CachingResourceTransformer} 持有
 *     {@code org.springframework.cache.Cache}（默认由 {@code ResourceChainRegistration} 创建的
 *     {@code ConcurrentMapCache("spring-resource-chain-cache")}，两者共享同一个 Cache）→ 调用
 *     {@code getCache().clear()} 清空。</li>
 * </ul>
 *
 * <p>由于主代码模块未以编译期依赖引入 {@code spring-webmvc}，Spring Web 类全部以类名 + 反射访问；
 * 这些缓存对象通常不是上下文中的顶层 Bean，而是挂在静态资源 {@code ResourceHttpRequestHandler}
 * 的解析链里，因此按以下路径收集：</p>
 * <ol>
 *     <li>直接注册的 {@code CachingResourceResolver} / {@code CachingResourceTransformer} Bean；</li>
 *     <li>直接注册的 {@code ResourceHttpRequestHandler} Bean；</li>
 *     <li>{@code ResourceUrlProvider} Bean 的 {@code handlerMap}；</li>
 *     <li>{@code AbstractUrlHandlerMapping} Bean（如 {@code resourceHandlerMapping}）的
 *     {@code handlerMap}。</li>
 * </ol>
 *
 * <p>缺失 Spring Web 类、无活跃上下文或无匹配缓存时安静跳过；单个上下文、单个 Bean、单个 Cache
 * 清理失败被隔离并记录日志，不影响其它缓存与插件主流程。</p>
 */
final class SpringStaticResourceRefresher {

    private static final String[] STATIC_EXTENSIONS = {
            ".html", ".htm", ".js", ".css",
            ".png", ".jpg", ".jpeg", ".gif", ".svg", ".ico",
            ".woff", ".woff2", ".ttf", ".map"
    };

    private static final String CACHING_RESOURCE_RESOLVER =
            "org.springframework.web.servlet.resource.CachingResourceResolver";
    private static final String CACHING_RESOURCE_TRANSFORMER =
            "org.springframework.web.servlet.resource.CachingResourceTransformer";
    private static final String RESOURCE_HTTP_REQUEST_HANDLER =
            "org.springframework.web.servlet.resource.ResourceHttpRequestHandler";
    private static final String RESOURCE_URL_PROVIDER =
            "org.springframework.web.servlet.resource.ResourceUrlProvider";
    private static final String ABSTRACT_URL_HANDLER_MAPPING =
            "org.springframework.web.servlet.handler.AbstractUrlHandlerMapping";

    private SpringStaticResourceRefresher() {
    }

    /**
     * 资源变更事件入口：路径集合中任意一个命中静态资源扩展名时，清理所有活跃 Spring 上下文中的
     * Spring MVC 静态资源缓存；否则直接返回。
     */
    static void refresh(Collection<Path> paths) {
        if (!containsStaticResource(paths)) {
            return;
        }
        List<ConfigurableApplicationContext> contexts = SpringContextRegistry.getActiveContexts();
        if (contexts.isEmpty()) {
            HotReloadLog.debug("[spring] no active Spring context, static resource cache refresh skipped");
            return;
        }
        for (ConfigurableApplicationContext context : contexts) {
            try {
                refreshContext(context);
            } catch (Throwable t) {
                Throwable cause = unwrap(t);
                HotReloadLog.warn("[spring] static resource cache refresh failed for context "
                        + safeName(context) + ": " + cause, cause);
            }
        }
    }

    /**
     * 判断资源路径集合中是否存在静态资源文件。
     */
    static boolean containsStaticResource(Collection<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return false;
        }
        for (Path path : paths) {
            if (isStaticResource(path)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断单个资源路径是否为静态资源文件（按扩展名匹配，大小写不敏感）。
     */
    static boolean isStaticResource(Path path) {
        if (path == null) {
            return false;
        }
        Path fileName = path.getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString().toLowerCase(Locale.ROOT);
        for (String extension : STATIC_EXTENSIONS) {
            if (name.endsWith(extension)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 上下文内的缓存收集与清理
    // ------------------------------------------------------------------

    private static void refreshContext(ConfigurableApplicationContext context) {
        ClassLoader loader = safeClassLoader(context);
        Class<?> resolverClass = loadClass(CACHING_RESOURCE_RESOLVER, loader);
        Class<?> transformerClass = loadClass(CACHING_RESOURCE_TRANSFORMER, loader);
        if (resolverClass == null && transformerClass == null) {
            HotReloadLog.debug("[spring] Spring Web static resource caching classes are not on the classpath, "
                    + "static resource cache refresh skipped");
            return;
        }
        Class<?> handlerClass = loadClass(RESOURCE_HTTP_REQUEST_HANDLER, loader);
        Class<?> urlProviderClass = loadClass(RESOURCE_URL_PROVIDER, loader);
        Class<?> urlHandlerMappingClass = loadClass(ABSTRACT_URL_HANDLER_MAPPING, loader);

        String contextName = safeName(context);
        List<CacheTarget> targets = new ArrayList<>();
        Set<Object> seenCaches = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Object> seenHandlers = Collections.newSetFromMap(new IdentityHashMap<>());

        // 1. 直接注册的 CachingResourceResolver / CachingResourceTransformer Bean
        collectCacheBeans(context, resolverClass, targets, seenCaches, contextName);
        collectCacheBeans(context, transformerClass, targets, seenCaches, contextName);

        // 2. 直接注册的 ResourceHttpRequestHandler Bean
        List<Object> handlers = new ArrayList<>();
        if (handlerClass != null) {
            for (Map.Entry<?, ?> entry : beansOfType(context, handlerClass, contextName).entrySet()) {
                Object handler = entry.getValue();
                if (handler != null && seenHandlers.add(handler)) {
                    handlers.add(handler);
                }
            }
        }

        // 3. ResourceUrlProvider Bean 的 handlerMap
        if (urlProviderClass != null) {
            for (Map.Entry<?, ?> entry : beansOfType(context, urlProviderClass, contextName).entrySet()) {
                Object provider = entry.getValue();
                if (provider == null) {
                    continue;
                }
                String label = "ResourceUrlProvider bean '" + entry.getKey() + "'";
                try {
                    collectHandlers(provider, "getHandlerMap", handlerClass, handlers, seenHandlers);
                } catch (Throwable t) {
                    Throwable cause = unwrap(t);
                    HotReloadLog.warn("[spring] failed to read " + label + " in context " + contextName
                            + ": " + cause, cause);
                }
            }
        }

        // 4. AbstractUrlHandlerMapping Bean（如 resourceHandlerMapping）的 handlerMap
        if (urlHandlerMappingClass != null) {
            for (Map.Entry<?, ?> entry : beansOfType(context, urlHandlerMappingClass, contextName).entrySet()) {
                Object mapping = entry.getValue();
                if (mapping == null) {
                    continue;
                }
                String label = "HandlerMapping bean '" + entry.getKey() + "'";
                try {
                    collectHandlers(mapping, "getHandlerMap", handlerClass, handlers, seenHandlers);
                } catch (Throwable t) {
                    Throwable cause = unwrap(t);
                    HotReloadLog.warn("[spring] failed to read " + label + " in context " + contextName
                            + ": " + cause, cause);
                }
            }
        }

        // 5. 从每个 ResourceHttpRequestHandler 的 resolver / transformer 链中找 Caching*
        for (Object handler : handlers) {
            String label = "ResourceHttpRequestHandler " + handler.getClass().getSimpleName();
            collectHandlerCaches(handler, resolverClass, transformerClass, label,
                    targets, seenCaches, contextName);
        }

        // 6. 逐个 Cache 清空，单独隔离异常
        int cleared = 0;
        for (CacheTarget target : targets) {
            try {
                invokeNoArg(target.cache, "clear");
                cleared++;
                HotReloadLog.debug("[spring] cleared static resource cache (" + target.label + ") in context "
                        + contextName);
            } catch (Throwable t) {
                Throwable cause = unwrap(t);
                HotReloadLog.warn("[spring] failed to clear static resource cache (" + target.label
                        + ") in context " + contextName + ": " + cause, cause);
            }
        }
        if (cleared > 0) {
            HotReloadLog.info("[spring] cleared " + cleared + " static resource cache(s) for context "
                    + contextName);
        } else {
            HotReloadLog.debug("[spring] no static resource cache found to clear for context " + contextName);
        }
    }

    private static void collectCacheBeans(ConfigurableApplicationContext context, Class<?> cacheBeanType,
                                          List<CacheTarget> targets, Set<Object> seenCaches, String contextName) {
        if (cacheBeanType == null) {
            return;
        }
        for (Map.Entry<?, ?> entry : beansOfType(context, cacheBeanType, contextName).entrySet()) {
            Object bean = entry.getValue();
            if (bean == null) {
                continue;
            }
            collectCache(bean, bean.getClass().getSimpleName() + " bean '" + entry.getKey() + "'",
                    targets, seenCaches, contextName);
        }
    }

    private static void collectHandlerCaches(Object handler, Class<?> resolverClass, Class<?> transformerClass,
                                             String label, List<CacheTarget> targets, Set<Object> seenCaches,
                                             String contextName) {
        for (String getter : new String[]{"getResourceResolvers", "getResourceTransformers"}) {
            Object chain;
            try {
                chain = invokeNoArg(handler, getter);
            } catch (Throwable t) {
                Throwable cause = unwrap(t);
                HotReloadLog.warn("[spring] failed to read " + getter + " of " + label
                        + " in context " + contextName + ": " + cause, cause);
                continue;
            }
            if (!(chain instanceof Iterable<?> iterable)) {
                continue;
            }
            for (Object item : iterable) {
                if (item == null) {
                    continue;
                }
                boolean caching = (resolverClass != null && resolverClass.isInstance(item))
                        || (transformerClass != null && transformerClass.isInstance(item));
                if (caching) {
                    collectCache(item, label + " -> " + item.getClass().getSimpleName(),
                            targets, seenCaches, contextName);
                }
            }
        }
    }

    private static void collectCache(Object resolverOrTransformer, String label, List<CacheTarget> targets,
                                     Set<Object> seenCaches, String contextName) {
        Object cache;
        try {
            cache = invokeNoArg(resolverOrTransformer, "getCache");
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[spring] failed to read Cache from " + label + " in context " + contextName
                    + ": " + cause, cause);
            return;
        }
        if (cache == null) {
            HotReloadLog.debug("[spring] " + label + " has no Cache, skipped");
            return;
        }
        if (seenCaches.add(cache)) {
            targets.add(new CacheTarget(cache, label));
        }
    }

    private static void collectHandlers(Object provider, String getter, Class<?> handlerClass,
                                        List<Object> handlers, Set<Object> seenHandlers) throws Exception {
        Object result = invokeNoArg(provider, getter);
        if (!(result instanceof Map<?, ?> map)) {
            return;
        }
        for (Object handler : map.values()) {
            if (handler == null) {
                continue;
            }
            if (handlerClass != null && !handlerClass.isInstance(handler)) {
                continue;
            }
            if (seenHandlers.add(handler)) {
                handlers.add(handler);
            }
        }
    }

    private static Map<?, ?> beansOfType(ConfigurableApplicationContext context, Class<?> beanType,
                                         String contextName) {
        try {
            Map<?, ?> beans = context.getBeansOfType(beanType);
            return beans == null ? Collections.emptyMap() : beans;
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[spring] failed to look up " + beanType.getName() + " beans in context "
                    + contextName + ": " + cause, cause);
            return Collections.emptyMap();
        }
    }

    private static String safeName(ConfigurableApplicationContext context) {
        try {
            Object displayName = context.getDisplayName();
            if (displayName != null) {
                return String.valueOf(displayName);
            }
        } catch (Throwable ignored) {
            // 退回到类名
        }
        return context.getClass().getName();
    }

    private static ClassLoader safeClassLoader(ConfigurableApplicationContext context) {
        try {
            ClassLoader loader = context.getClassLoader();
            if (loader != null) {
                return loader;
            }
        } catch (Throwable ignored) {
            // 退回到默认加载顺序
        }
        return Thread.currentThread().getContextClassLoader();
    }

    // ------------------------------------------------------------------
    // 反射辅助
    // ------------------------------------------------------------------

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

    private static Object invokeNoArg(Object target, String methodName) throws Exception {
        if (target == null) {
            throw new IllegalArgumentException("cannot invoke " + methodName + "() on null target");
        }
        Method method = findNoArgMethod(target.getClass(), methodName);
        if (method == null) {
            throw new NoSuchMethodException(target.getClass().getName() + "#" + methodName + "()");
        }
        try {
            method.setAccessible(true);
        } catch (Throwable ignored) {
            // public method may still be invokable
        }
        try {
            return method.invoke(target);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw e;
        }
    }

    private static Class<?> loadClass(String name, ClassLoader primary) {
        if (primary != null) {
            try {
                return Class.forName(name, false, primary);
            } catch (Throwable ignored) {
                // try next loader
            }
        }
        ClassLoader tccl = null;
        try {
            tccl = Thread.currentThread().getContextClassLoader();
        } catch (Throwable ignored) {
            // ignore
        }
        if (tccl != null && tccl != primary) {
            try {
                return Class.forName(name, false, tccl);
            } catch (Throwable ignored) {
                // try next loader
            }
        }
        ClassLoader own = SpringStaticResourceRefresher.class.getClassLoader();
        if (own != null && own != primary && own != tccl) {
            try {
                return Class.forName(name, false, own);
            } catch (Throwable ignored) {
                // try next loader
            }
        }
        try {
            return Class.forName(name, false, ClassLoader.getSystemClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Throwable unwrap(Throwable t) {
        Throwable current = t;
        while (current instanceof InvocationTargetException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static final class CacheTarget {
        private final Object cache;
        private final String label;

        private CacheTarget(Object cache, String label) {
            this.cache = cache;
            this.label = label;
        }
    }
}
