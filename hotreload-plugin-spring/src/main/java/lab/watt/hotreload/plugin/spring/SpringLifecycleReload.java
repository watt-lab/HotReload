package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.Lifecycle;
import org.springframework.context.LifecycleProcessor;
import org.springframework.context.Phased;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.support.DefaultLifecycleProcessor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 刷新/销毁 Bean 时同步维护 Spring Lifecycle 状态：
 * <ul>
 *     <li>销毁旧实例前停止正在运行的 {@link Lifecycle} / {@link SmartLifecycle} Bean：
 *         用只包含本次待停止 Bean 的局部 {@link DefaultLifecycleProcessor}，按 phase 从高到低、
 *         依赖方先于被依赖方停止，等待 SmartLifecycle 回调与容器关闭时一致；</li>
 *     <li>重建后启动原本运行中的新实例（以及运行中容器下新增的 autoStartup SmartLifecycle）：
 *         按 phase 从低到高、被依赖方先于依赖方启动，单个 Bean 失败只告警不影响其它 Bean。</li>
 * </ul>
 */
final class SpringLifecycleReload {

    private static final String LIFECYCLE_PROCESSOR_BEAN_NAME = "lifecycleProcessor";

    private SpringLifecycleReload() {
    }

    /**
     * 停止给定 Bean 及其传递依赖方中正在运行的 Lifecycle 单例，返回被停止的 Bean 名（供重建后启动）。
     */
    static Set<String> stop(ConfigurableApplicationContext context, Collection<String> beanNames) {
        Set<String> stopped = new LinkedHashSet<>();
        if (context == null || beanNames == null || beanNames.isEmpty()) {
            return stopped;
        }
        try {
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            Map<String, Lifecycle> running = collectRunningLifecycleBeans(factory, beanNames);
            if (running.isEmpty()) {
                return stopped;
            }
            stopped.addAll(running.keySet());
            HotReloadLog.debug("[spring] stopping Lifecycle bean(s) before destroy: " + running.keySet());
            try {
                new StopProcessor(factory, contextProcessor(context), running).stopBeansOnly();
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] failed to stop Lifecycle bean(s) " + running.keySet() + ": " + t);
            }
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] Lifecycle stop failed: " + t, t);
        }
        return stopped;
    }

    /**
     * 启动给定 Bean 中已重建且仍存在的 Lifecycle 单例；容器未运行时不做任何事。
     */
    static void start(ConfigurableApplicationContext context, Collection<String> beanNames) {
        if (context == null || beanNames == null || beanNames.isEmpty()) {
            return;
        }
        try {
            if (!isContextRunning(context)) {
                return;
            }
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            Map<String, Lifecycle> beans = new LinkedHashMap<>();
            for (String beanName : beanNames) {
                String name = BeanFactoryUtils.transformedBeanName(beanName);
                Lifecycle bean = lifecycleSingleton(factory, name);
                if (bean != null) {
                    beans.put(name, bean);
                }
            }
            if (beans.isEmpty()) {
                return;
            }
            Map<Integer, List<String>> phases = new TreeMap<>();
            for (Map.Entry<String, Lifecycle> entry : beans.entrySet()) {
                phases.computeIfAbsent(phaseOf(entry.getValue()), phase -> new ArrayList<>()).add(entry.getKey());
            }
            for (List<String> names : phases.values()) {
                for (String name : names) {
                    startBean(factory, beans, name);
                }
            }
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] Lifecycle start failed: " + t, t);
        }
    }

    /**
     * 对运行中容器里新增的 SmartLifecycle（autoStartup=true）调用 start()。
     */
    static void startAutoStartup(ConfigurableApplicationContext context, Collection<String> beanNames) {
        if (context == null || beanNames == null || beanNames.isEmpty() || !isContextRunning(context)) {
            return;
        }
        try {
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            Set<String> toStart = new LinkedHashSet<>();
            for (String beanName : beanNames) {
                String name = BeanFactoryUtils.transformedBeanName(beanName);
                Lifecycle bean = lifecycleSingleton(factory, name);
                if (bean instanceof SmartLifecycle && isAutoStartup(name, bean) && !isRunning(name, bean)) {
                    toStart.add(name);
                }
            }
            start(context, toStart);
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] Lifecycle auto-start failed: " + t, t);
        }
    }

    private static Map<String, Lifecycle> collectRunningLifecycleBeans(ConfigurableListableBeanFactory factory,
                                                                       Collection<String> beanNames) {
        Map<String, Lifecycle> running = new LinkedHashMap<>();
        Set<Lifecycle> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<String> queue = new ArrayDeque<>();
        for (String beanName : beanNames) {
            if (beanName != null) {
                queue.add(BeanFactoryUtils.transformedBeanName(beanName));
            }
        }
        Set<String> checked = new HashSet<>();
        while (!queue.isEmpty()) {
            String name = queue.poll();
            if (!checked.add(name)) {
                continue;
            }
            Lifecycle bean = lifecycleSingleton(factory, name);
            if (bean != null && seen.add(bean) && isRunning(name, bean)) {
                running.put(name, bean);
            }
            try {
                queue.addAll(Arrays.asList(factory.getDependentBeans(name)));
            } catch (Throwable ignored) {
                // ignore
            }
        }
        return running;
    }

    private static void startBean(ConfigurableListableBeanFactory factory, Map<String, Lifecycle> beans,
                                  String beanName) {
        Lifecycle bean = beans.remove(beanName);
        if (bean == null) {
            return;
        }
        try {
            for (String dependency : factory.getDependenciesForBean(beanName)) {
                startBean(factory, beans, BeanFactoryUtils.transformedBeanName(dependency));
            }
        } catch (Throwable ignored) {
            // 依赖关系不可用时按 phase 顺序启动
        }
        try {
            if (!bean.isRunning()) {
                HotReloadLog.debug("[spring] starting Lifecycle bean '" + beanName + "'");
                bean.start();
            }
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] failed to start Lifecycle bean '" + beanName + "': " + t);
        }
    }

    private static Lifecycle lifecycleSingleton(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            if (!factory.containsSingleton(beanName)) {
                return null;
            }
            Object bean = factory.getSingleton(beanName);
            if (bean instanceof Lifecycle lifecycle && !(bean instanceof LifecycleProcessor)) {
                return lifecycle;
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    private static Object contextProcessor(ConfigurableApplicationContext context) {
        try {
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            return factory.containsSingleton(LIFECYCLE_PROCESSOR_BEAN_NAME)
                    ? factory.getSingleton(LIFECYCLE_PROCESSOR_BEAN_NAME) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isContextRunning(ConfigurableApplicationContext context) {
        try {
            if (!context.isRunning()) {
                return false;
            }
            Object processor = contextProcessor(context);
            if (processor instanceof LifecycleProcessor lifecycleProcessor) {
                return lifecycleProcessor.isRunning();
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int phaseOf(Lifecycle bean) {
        try {
            return bean instanceof Phased phased ? phased.getPhase() : 0;
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] cannot get phase of Lifecycle bean " + bean.getClass().getName() + ": " + t);
            return 0;
        }
    }

    private static boolean isRunning(String beanName, Lifecycle bean) {
        try {
            return bean.isRunning();
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] cannot check running state of Lifecycle bean '" + beanName + "': " + t);
            return false;
        }
    }

    private static boolean isAutoStartup(String beanName, Lifecycle bean) {
        try {
            return ((SmartLifecycle) bean).isAutoStartup();
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] cannot check autoStartup of Lifecycle bean '" + beanName + "': " + t);
            return false;
        }
    }

    /**
     * 只看到本次待停止 Bean 的局部 LifecycleProcessor，沿用容器 LifecycleProcessor 的关闭超时配置。
     */
    private static final class StopProcessor extends DefaultLifecycleProcessor {

        private final Map<String, Lifecycle> beans;

        StopProcessor(ConfigurableListableBeanFactory beanFactory, Object contextProcessor,
                      Map<String, Lifecycle> beans) {
            this.beans = new LinkedHashMap<>(beans);
            setBeanFactory(beanFactory);
            copyShutdownTimeouts(contextProcessor);
        }

        private void copyShutdownTimeouts(Object contextProcessor) {
            if (!(contextProcessor instanceof DefaultLifecycleProcessor)) {
                return;
            }
            Object timeout = SpringFieldSupport.readField(contextProcessor, "timeoutPerShutdownPhase");
            if (timeout instanceof Long value) {
                setTimeoutPerShutdownPhase(value);
            }
            Object phaseTimeouts = SpringFieldSupport.readField(contextProcessor, "timeoutsForShutdownPhases");
            if (phaseTimeouts instanceof Map<?, ?> source) {
                Map<Integer, Long> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : source.entrySet()) {
                    if (entry.getKey() instanceof Integer phase && entry.getValue() instanceof Long value) {
                        copy.put(phase, value);
                    }
                }
                if (!copy.isEmpty()) {
                    setTimeoutsForShutdownPhases(copy);
                }
            }
        }

        void stopBeansOnly() {
            stop();
        }

        @Override
        protected Map<String, Lifecycle> getLifecycleBeans() {
            return new LinkedHashMap<>(beans);
        }

        @Override
        protected int getPhase(Lifecycle bean) {
            return phaseOf(bean);
        }
    }
}
