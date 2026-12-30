package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.AbstractApplicationEventMulticaster;
import org.springframework.context.event.ApplicationEventMulticaster;
import org.springframework.context.event.ApplicationListenerMethodAdapter;
import org.springframework.context.event.EventListenerMethodProcessor;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Set;

/**
 * @EventListener 热注册：对刷新 / 新增的 Bean 摘掉旧监听器并按当前类重新扫描注册 @EventListener 方法。
 */
final class SpringEventListenerRefresher {

    private SpringEventListenerRefresher() {
    }

    static void refreshListeners(ConfigurableApplicationContext context, Collection<String> beanNames) {
        if (beanNames == null || beanNames.isEmpty()) {
            return;
        }
        try {
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            removeAdapters(context, beanNames);
            String[] processorNames = factory.getBeanNamesForType(EventListenerMethodProcessor.class, true, false);
            if (processorNames.length == 0) {
                return;
            }
            Method processBean = EventListenerMethodProcessor.class.getDeclaredMethod(
                    "processBean", String.class, Class.class);
            processBean.setAccessible(true);
            for (String processorName : processorNames) {
                Object processor = factory.getBean(processorName);
                Field nonAnnotatedField = EventListenerMethodProcessor.class.getDeclaredField("nonAnnotatedClasses");
                nonAnnotatedField.setAccessible(true);
                Object nonAnnotated = nonAnnotatedField.get(processor);
                for (String beanName : beanNames) {
                    Object bean = factory.containsSingleton(beanName) ? factory.getSingleton(beanName) : null;
                    if (bean == null) {
                        continue;
                    }
                    try {
                        if (nonAnnotated instanceof Set<?> set) {
                            ((Set<Object>) set).remove(bean.getClass());
                        }
                        processBean.invoke(processor, beanName, bean.getClass());
                    } catch (Throwable t) {
                        HotReloadLog.warn("[spring] event listener refresh failed for " + beanName + ": " + t);
                    }
                }
            }
            HotReloadLog.debug("[spring] event listeners refreshed for " + beanNames);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] event listener refresh skipped: " + t);
        }
    }

    static void removeListeners(ConfigurableApplicationContext context, Collection<String> beanNames) {
        if (beanNames == null || beanNames.isEmpty()) {
            return;
        }
        try {
            removeAdapters(context, beanNames);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] event listener removal skipped: " + t);
        }
    }

    @SuppressWarnings("unchecked")
    private static void removeAdapters(ConfigurableApplicationContext context, Collection<String> beanNames) {
        ApplicationEventMulticaster multicaster;
        try {
            multicaster = context.getBeanFactory().getBean(ApplicationEventMulticaster.class);
        } catch (Throwable t) {
            return;
        }
        if (!(multicaster instanceof AbstractApplicationEventMulticaster aem)) {
            return;
        }
        aem.removeApplicationListeners(listener -> {
            if (!(listener instanceof ApplicationListenerMethodAdapter)) {
                return false;
            }
            String name = adapterBeanName(listener);
            return name != null && beanNames.contains(name);
        });
    }

    private static String adapterBeanName(Object adapter) {
        try {
            Field field = ApplicationListenerMethodAdapter.class.getDeclaredField("beanName");
            field.setAccessible(true);
            Object value = field.get(adapter);
            return value == null ? null : String.valueOf(value);
        } catch (Throwable t) {
            return null;
        }
    }
}