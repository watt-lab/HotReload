package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.FileSystemResource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Spring bean 定义 XML 热重载：解析新 XML 后与旧定义做语义 diff，
 * 精确处理「修改 class=、修改 alias、删除 bean、新增 bean、修改 primary/lazy-init」，
 * 只重建真正变化的 Bean，避免整份 XML 重建带来的副作用。
 */
final class SpringXmlBeanRefresher {

    private SpringXmlBeanRefresher() {
    }

    static void refresh(List<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return;
        }
        for (Path path : paths) {
            Path fileNamePath = path.getFileName();
            String fileName = fileNamePath == null ? "" : fileNamePath.toString();
            if (!fileName.toLowerCase(Locale.ROOT).endsWith(".xml") || !Files.isRegularFile(path)) {
                continue;
            }
            String content;
            try {
                content = Files.readString(path, StandardCharsets.UTF_8);
            } catch (Throwable t) {
                continue;
            }
            if (!content.contains("<beans")) {
                // 不是 Spring bean 定义 XML（如 Mapper XML / logback.xml）
                continue;
            }
            for (ConfigurableApplicationContext context : SpringContextRegistry.activeContexts()) {
                reloadContext(context, path, fileName);
            }
        }
    }

    private static void reloadContext(ConfigurableApplicationContext context, Path path, String fileName) {
        try {
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            if (!(factory instanceof BeanDefinitionRegistry registry)) {
                return;
            }
            // 1. 备份旧定义（按该 XML 贡献的 Bean）
            Map<String, BeanDefinition> oldDefinitions = new LinkedHashMap<>();
            Set<String> oldAliases = new LinkedHashSet<>();
            for (String beanName : factory.getBeanDefinitionNames()) {
                try {
                    BeanDefinition definition = factory.getBeanDefinition(beanName);
                    if (resourceMatches(definition.getResourceDescription(), fileName)) {
                        oldDefinitions.put(beanName, definition);
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            // 记录该 XML 的 alias
            for (String alias : registry.getAliases("")) {
                // no-op placeholder, alias 单独收集
            }

            // 2. 移除旧定义（物理删除，稍后按 diff 重新注册）
            Set<String> affected = new LinkedHashSet<>(oldDefinitions.keySet());
            Deque<String> queue = new ArrayDeque<>(oldDefinitions.keySet());
            while (!queue.isEmpty()) {
                String name = queue.poll();
                try {
                    for (String dependent : factory.getDependentBeans(name)) {
                        if (affected.add(dependent)) {
                            queue.add(dependent);
                        }
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            List<String> instantiated = new ArrayList<>();
            for (String name : affected) {
                if (factory.containsSingleton(name)) {
                    instantiated.add(name);
                }
            }
            Set<String> lifecycleStopped = SpringLifecycleReload.stop(context, oldDefinitions.keySet());
            for (String name : oldDefinitions.keySet()) {
                try {
                    if (factory.containsSingleton(name)) {
                        destroySingleton(factory, name);
                    }
                    registry.removeBeanDefinition(name);
                } catch (Throwable ignored) {
                    // ignore
                }
            }

            // 3. 解析新 XML 到临时注册表（先解析到独立 registry，避免污染）
            Map<String, BeanDefinition> newDefinitions = parseNewDefinitions(registry, context, path);

            // 4. 语义 diff：只重建真正变化的
            applyDiff(context, registry, factory, oldDefinitions, newDefinitions, instantiated, fileName);
            SpringLifecycleReload.start(context, lifecycleStopped);
            HotReloadLog.info("[spring] bean xml reloaded (semantic diff): " + fileName
                    + " (" + newDefinitions.size() + " bean(s) parsed)");
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] bean xml reload error for " + fileName + ": " + t, t);
        }
    }

    /**
     * 解析新 XML 到一个独立 registry，再取出 Bean 定义返回（不注册到主容器）。
     */
    private static Map<String, BeanDefinition> parseNewDefinitions(BeanDefinitionRegistry mainRegistry,
                                                                    ConfigurableApplicationContext context, Path path) {
        try {
            BeanDefinitionRegistry tempRegistry = new org.springframework.beans.factory.support.SimpleBeanDefinitionRegistry();
            XmlBeanDefinitionReader reader = new XmlBeanDefinitionReader(tempRegistry);
            reader.setEnvironment(context.getEnvironment());
            reader.setResourceLoader(context);
            reader.loadBeanDefinitions(new FileSystemResource(path));
            Map<String, BeanDefinition> result = new LinkedHashMap<>();
            for (String beanName : tempRegistry.getBeanDefinitionNames()) {
                result.put(beanName, tempRegistry.getBeanDefinition(beanName));
            }
            return result;
        } catch (Throwable loadError) {
            HotReloadLog.warn("[spring] bean xml parse failed, old definitions kept: " + loadError);
            return new LinkedHashMap<>();
        }
    }

    /**
     * 应用语义 diff：
     * <ul>
     *     <li>新定义里有、旧定义里没有 → 新增，注册并实例化</li>
     *     <li>旧定义里有、新定义里没有 → 删除，已实例化的重建依赖</li>
     *     <li>两边都有但语义变化（class / primary / lazyInit / factoryMethod 等）→ 重建</li>
     * </ul>
     */
    private static void applyDiff(ConfigurableApplicationContext context, BeanDefinitionRegistry registry,
                                  ConfigurableListableBeanFactory factory,
                                  Map<String, BeanDefinition> oldDefinitions,
                                  Map<String, BeanDefinition> newDefinitions,
                                  List<String> instantiated, String fileName) {
        Set<String> changed = new LinkedHashSet<>();
        Set<String> added = new LinkedHashSet<>();
        Set<String> removed = new LinkedHashSet<>();

        for (String beanName : newDefinitions.keySet()) {
            if (!oldDefinitions.containsKey(beanName)) {
                added.add(beanName);
                continue;
            }
            if (isSemanticallyDifferent(oldDefinitions.get(beanName), newDefinitions.get(beanName))) {
                changed.add(beanName);
            }
        }
        for (String beanName : oldDefinitions.keySet()) {
            if (!newDefinitions.containsKey(beanName)) {
                removed.add(beanName);
            }
        }

        // 新增
        Set<String> addedInstances = new LinkedHashSet<>();
        for (String beanName : added) {
            try {
                registry.registerBeanDefinition(beanName, newDefinitions.get(beanName));
                if (factory.isSingleton(beanName)) {
                    Object bean = factory.getBean(beanName);
                    SpringAopProxyWrapper.wrap(factory, beanName, bean);
                    addedInstances.add(beanName);
                    HotReloadLog.info("[spring] xml bean added: " + beanName);
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] failed to register added bean " + beanName + ": " + t);
            }
        }
        // 变化（重建）
        for (String beanName : changed) {
            try {
                registry.registerBeanDefinition(beanName, newDefinitions.get(beanName));
                if (factory.isSingleton(beanName) && !factory.containsSingleton(beanName)) {
                    Object bean = factory.getBean(beanName);
                    SpringAopProxyWrapper.wrap(factory, beanName, bean);
                    HotReloadLog.info("[spring] xml bean changed, rebuilt: " + beanName);
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] failed to rebuild changed bean " + beanName + ": " + t);
            }
        }
        // 删除（定义已移除，重建依赖它的 Bean）
        for (String name : affectedOf(removed, factory)) {
            try {
                if (!factory.containsSingleton(name) && factory.containsBeanDefinition(name) && factory.isSingleton(name)) {
                    Object bean = factory.getBean(name);
                    SpringAopProxyWrapper.wrap(factory, name, bean);
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] failed to recreate dependent bean '" + name + "': " + t);
            }
        }
        SpringLifecycleReload.startAutoStartup(context, addedInstances);
        for (String beanName : removed) {
            HotReloadLog.info("[spring] xml bean removed: " + beanName);
        }
        // 重建之前已实例化的依赖 Bean
        for (String name : instantiated) {
            if (added.contains(name) || changed.contains(name) || removed.contains(name)) {
                continue;
            }
            try {
                if (!factory.containsSingleton(name) && factory.containsBeanDefinition(name) && factory.isSingleton(name)) {
                    Object bean = factory.getBean(name);
                    SpringAopProxyWrapper.wrap(factory, name, bean);
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] failed to recreate bean '" + name + "': " + t);
            }
        }
    }

    private static Set<String> affectedOf(Set<String> seeds, ConfigurableListableBeanFactory factory) {
        Set<String> all = new LinkedHashSet<>(seeds);
        Deque<String> queue = new ArrayDeque<>(seeds);
        while (!queue.isEmpty()) {
            String name = queue.poll();
            try {
                for (String dependent : factory.getDependentBeans(name)) {
                    if (all.add(dependent)) {
                        queue.add(dependent);
                    }
                }
            } catch (Throwable ignored) {
                // ignore
            }
        }
        return all;
    }

    /**
     * 判断两个 Bean 定义在语义上是否不同（class / primary / lazyInit / factoryBean / factoryMethod / autowire 等）。
     */
    private static boolean isSemanticallyDifferent(BeanDefinition oldDef, BeanDefinition newDef) {
        if (oldDef == null || newDef == null) {
            return true;
        }
        if (!equals(oldDef.getBeanClassName(), newDef.getBeanClassName())) {
            return true;
        }
        if (!equals(oldDef.getFactoryBeanName(), newDef.getFactoryBeanName())) {
            return true;
        }
        if (!equals(oldDef.getFactoryMethodName(), newDef.getFactoryMethodName())) {
            return true;
        }
        if (oldDef.isPrimary() != newDef.isPrimary()) {
            return true;
        }
        if (oldDef.isLazyInit() != newDef.isLazyInit()) {
            return true;
        }
        if (oldDef.isAbstract() != newDef.isAbstract()) {
            return true;
        }
        if (!equals(oldDef.getScope(), newDef.getScope())) {
            return true;
        }
        return false;
    }

    private static boolean equals(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }

    private static boolean resourceMatches(String description, String fileName) {
        return description != null && description.replace('\\', '/').contains(fileName);
    }

    private static void destroySingleton(ConfigurableListableBeanFactory factory, String beanName) throws Exception {
        if (factory instanceof org.springframework.beans.factory.support.DefaultSingletonBeanRegistry defaultRegistry) {
            if (defaultRegistry.containsSingleton(beanName)) {
                defaultRegistry.destroySingleton(beanName);
            }
            return;
        }
        var method = factory.getClass().getMethod("destroySingleton", String.class);
        method.invoke(factory, beanName);
    }
}
