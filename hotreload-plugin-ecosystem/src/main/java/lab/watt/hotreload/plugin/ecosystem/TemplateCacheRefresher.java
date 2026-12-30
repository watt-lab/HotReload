package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.core.HotReloadLog;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 模板缓存热重载器：资源变更事件命中 Thymeleaf / FreeMarker 模板文件时清理活跃 Spring 上下文中的模板缓存，
 * 使修改后的模板无需重启即可生效。
 *
 * <p>模板扩展名匹配 {@code .html}/{@code .htm}/{@code .ftl}（大小写不敏感）。命中后通过反射从
 * {@code lab.watt.hotreload.plugin.spring.SpringContextRegistry#getActiveContexts()} 取得所有活跃
 * Spring {@code ApplicationContext}，遍历其中 Bean 并逐一清理：</p>
 * <ul>
 *     <li><b>Thymeleaf</b>：{@code org.thymeleaf.TemplateEngine}（含 {@code SpringTemplateEngine} 等子类）
 *     → {@code getCacheManager().clearAllCaches()}</li>
 *     <li><b>FreeMarker</b>：{@code freemarker.template.Configuration} → {@code clearTemplateCache()}；
 *     Spring 的 {@code FreeMarkerConfigurer}（{@code org.springframework.ui.freemarker} 与
 *     {@code org.springframework.web.servlet.view.freemarker} 两个包名均支持）→
 *     {@code getConfiguration().clearTemplateCache()}；{@code FreeMarkerConfigurationFactoryBean} →
 *     {@code getObject().clearTemplateCache()}</li>
 * </ul>
 *
 * <p>模板库与 Spring 依赖全部通过类存在守卫 + 反射访问，不引入编译期模板引擎依赖；缺失库/上下文/路径时
 * 安静跳过。单个上下文、单个 Bean、单个引擎清理失败被隔离并记录日志，不影响其它引擎与插件主流程。</p>
 */
final class TemplateCacheRefresher {

    private static final String[] TEMPLATE_EXTENSIONS = {".html", ".htm", ".ftl"};

    private static final String SPRING_APPLICATION_CONTEXT = "org.springframework.context.ConfigurableApplicationContext";
    private static final String SPRING_CONTEXT_REGISTRY =
            "lab.watt.hotreload.plugin.spring.SpringContextRegistry";
    private static final String THYMELEAF_TEMPLATE_ENGINE = "org.thymeleaf.TemplateEngine";
    private static final String FREEMARKER_CONFIGURATION = "freemarker.template.Configuration";
    private static final String[] FREEMARKER_CONFIGURER_CLASSES = {
            "org.springframework.ui.freemarker.FreeMarkerConfigurer",
            "org.springframework.web.servlet.view.freemarker.FreeMarkerConfigurer"
    };
    private static final String FREEMARKER_CONFIGURATION_FACTORY_BEAN =
            "org.springframework.ui.freemarker.FreeMarkerConfigurationFactoryBean";

    private TemplateCacheRefresher() {
    }

    /**
     * 资源路径中任意一个命中模板扩展名时，清理所有活跃 Spring 上下文中的模板缓存；否则直接返回。
     */
    static void refresh(Collection<Path> paths) {
        if (!containsTemplatePath(paths)) {
            return;
        }
        if (loadClass(SPRING_APPLICATION_CONTEXT) == null || loadClass(SPRING_CONTEXT_REGISTRY) == null) {
            HotReloadLog.debug("[ecosystem] Spring context is not on the classpath, template cache refresh skipped");
            return;
        }
        if (loadClass(THYMELEAF_TEMPLATE_ENGINE) == null && loadClass(FREEMARKER_CONFIGURATION) == null) {
            HotReloadLog.debug("[ecosystem] Thymeleaf/FreeMarker is not on the classpath, template cache refresh skipped");
            return;
        }
        List<Object> contexts = activeContexts();
        if (contexts.isEmpty()) {
            HotReloadLog.debug("[ecosystem] no active Spring context, template cache refresh skipped");
            return;
        }
        for (Object context : contexts) {
            try {
                clearContext(context);
            } catch (Throwable t) {
                Throwable cause = unwrap(t);
                HotReloadLog.warn("[ecosystem] template cache cleanup failed for context "
                        + contextName(context) + ": " + cause, cause);
            }
        }
    }

    /**
     * 判断资源路径集合中是否存在模板文件（{@code .html}/{@code .htm}/{@code .ftl}）。
     */
    static boolean containsTemplatePath(Collection<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return false;
        }
        for (Path path : paths) {
            if (isTemplatePath(path)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断单个资源路径是否为模板文件（按扩展名匹配，大小写不敏感）。
     */
    static boolean isTemplatePath(Path path) {
        if (path == null) {
            return false;
        }
        Path fileName = path.getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString().toLowerCase(Locale.ROOT);
        for (String extension : TEMPLATE_EXTENSIONS) {
            if (name.endsWith(extension)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 上下文与 Bean 遍历
    // ------------------------------------------------------------------

    private static List<Object> activeContexts() {
        Class<?> registryClass = loadClass(SPRING_CONTEXT_REGISTRY);
        if (registryClass == null) {
            return Collections.emptyList();
        }
        try {
            Method method = registryClass.getMethod("getActiveContexts");
            try {
                method.setAccessible(true);
            } catch (Throwable ignored) {
                // 公开方法通常无需 setAccessible 即可调用
            }
            Object result = method.invoke(null);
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
            HotReloadLog.warn("[ecosystem] failed to read active Spring contexts: " + cause, cause);
            return Collections.emptyList();
        }
    }

    private static void clearContext(Object context) {
        boolean cleared = false;
        Class<?> templateEngineClass = loadClass(THYMELEAF_TEMPLATE_ENGINE);
        if (templateEngineClass != null) {
            cleared |= clearBeans(context, templateEngineClass, "Thymeleaf TemplateEngine",
                    TemplateCacheRefresher::clearThymeleafEngine);
        }
        Class<?> freemarkerConfigurationClass = loadClass(FREEMARKER_CONFIGURATION);
        if (freemarkerConfigurationClass != null) {
            cleared |= clearBeans(context, freemarkerConfigurationClass, "FreeMarker Configuration",
                    TemplateCacheRefresher::clearFreeMarkerConfiguration);
        }
        for (String configurerClassName : FREEMARKER_CONFIGURER_CLASSES) {
            Class<?> configurerClass = loadClass(configurerClassName);
            if (configurerClass != null) {
                cleared |= clearBeans(context, configurerClass, "FreeMarkerConfigurer",
                        TemplateCacheRefresher::clearFreeMarkerConfigurer);
            }
        }
        Class<?> factoryBeanClass = loadClass(FREEMARKER_CONFIGURATION_FACTORY_BEAN);
        if (factoryBeanClass != null) {
            cleared |= clearBeans(context, factoryBeanClass, "FreeMarkerConfigurationFactoryBean",
                    TemplateCacheRefresher::clearFreeMarkerConfigurationFactoryBean);
        }
        if (cleared) {
            HotReloadLog.info("[ecosystem] cleared template caches for Spring context " + contextName(context));
        }
    }

    private static boolean clearBeans(Object context, Class<?> beanType, String label, BeanCleaner cleaner) {
        Map<?, ?> beans;
        try {
            beans = beansOfType(context, beanType);
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[ecosystem] failed to look up " + label + " beans in context "
                    + contextName(context) + ": " + cause, cause);
            return false;
        }
        if (beans.isEmpty()) {
            return false;
        }
        boolean cleared = false;
        for (Map.Entry<?, ?> entry : beans.entrySet()) {
            Object bean = entry.getValue();
            if (bean == null) {
                continue;
            }
            String beanName = String.valueOf(entry.getKey());
            try {
                if (cleaner.clear(bean)) {
                    cleared = true;
                    HotReloadLog.debug("[ecosystem] cleared " + label + " template cache: " + beanName);
                }
            } catch (Throwable t) {
                Throwable cause = unwrap(t);
                HotReloadLog.warn("[ecosystem] failed to clear " + label + " template cache for bean '"
                        + beanName + "' in context " + contextName(context) + ": " + cause, cause);
            }
        }
        return cleared;
    }

    private static Map<?, ?> beansOfType(Object context, Class<?> beanType) throws Exception {
        Method method = context.getClass().getMethod("getBeansOfType", Class.class);
        try {
            method.setAccessible(true);
        } catch (Throwable ignored) {
            // 公开上下文类的公开方法无需 setAccessible
        }
        Object result = method.invoke(context, beanType);
        if (result instanceof Map<?, ?> map) {
            return map;
        }
        return Collections.emptyMap();
    }

    private static String contextName(Object context) {
        if (context == null) {
            return "<null>";
        }
        try {
            Object displayName = invokeNoArg(context, "getDisplayName");
            if (displayName != null) {
                return String.valueOf(displayName);
            }
        } catch (Throwable ignored) {
            // 无法读取显示名时退回到类名
        }
        return context.getClass().getName();
    }

    // ------------------------------------------------------------------
    // Thymeleaf / FreeMarker 清理动作
    // ------------------------------------------------------------------

    private static boolean clearThymeleafEngine(Object engine) throws Exception {
        Object cacheManager = invokeNoArg(engine, "getCacheManager");
        if (cacheManager == null) {
            HotReloadLog.debug("[ecosystem] Thymeleaf engine has no cache manager, skipped: "
                    + engine.getClass().getName());
            return false;
        }
        invokeNoArg(cacheManager, "clearAllCaches");
        return true;
    }

    private static boolean clearFreeMarkerConfiguration(Object configuration) throws Exception {
        invokeNoArg(configuration, "clearTemplateCache");
        return true;
    }

    private static boolean clearFreeMarkerConfigurer(Object configurer) throws Exception {
        Object configuration = invokeNoArg(configurer, "getConfiguration");
        if (configuration == null) {
            HotReloadLog.debug("[ecosystem] FreeMarkerConfigurer has no Configuration, skipped: "
                    + configurer.getClass().getName());
            return false;
        }
        invokeNoArg(configuration, "clearTemplateCache");
        return true;
    }

    private static boolean clearFreeMarkerConfigurationFactoryBean(Object factoryBean) throws Exception {
        Object configuration = invokeNoArg(factoryBean, "getObject");
        if (configuration == null) {
            HotReloadLog.debug("[ecosystem] FreeMarkerConfigurationFactoryBean has no Configuration yet, skipped");
            return false;
        }
        invokeNoArg(configuration, "clearTemplateCache");
        return true;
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
        ClassLoader own = TemplateCacheRefresher.class.getClassLoader();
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

    private static Throwable unwrap(Throwable t) {
        Throwable current = t;
        while (current instanceof InvocationTargetException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    @FunctionalInterface
    private interface BeanCleaner {
        /**
         * 清理单个 Bean 的模板缓存；返回 {@code true} 表示确实执行了清理。
         */
        boolean clear(Object bean) throws Exception;
    }
}
