package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.api.ClassFilesAddedEvent;
import lab.watt.hotreload.api.ClassFilesDeletedEvent;
import lab.watt.hotreload.api.ClassesRedefinedEvent;
import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.api.ReloadPlugin;
import lab.watt.hotreload.api.ResourceChangedEvent;
import lab.watt.hotreload.core.HotReloadLog;

/**
 * Spring 热重载插件：
 * <ul>
 *     <li>类重定义后刷新受影响的 Spring Bean（销毁并重建，连带依赖方）</li>
 *     <li>properties / yml / yaml 变更后刷新配置并重建使用配置的 Bean</li>
 *     <li>新增 @Component 类时自动注册为 Bean</li>
 * </ul>
 */
public final class SpringReloadPlugin implements ReloadPlugin {
    private volatile boolean active;

    @Override
    public String name() {
        return "spring";
    }

    @Override
    public void init(PluginEnvironment environment) {
        active = false;
        try {
            Class.forName("org.springframework.context.ConfigurableApplicationContext", false,
                    SpringReloadPlugin.class.getClassLoader());
        } catch (Throwable t) {
            HotReloadLog.info("[spring] Spring is not on the classpath, plugin inactive");
            return;
        }
        SpringInstrumentation.install(environment.instrumentation());
        active = true;
    }

    @Override
    public void onClassesRedefined(ClassesRedefinedEvent event) {
        if (!active) return;
        SpringBeanRefresher.refreshForClasses(event.classes());
        try {
            SpringDynamicDataSourceRefresher.refreshForClasses(event.classes());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] dynamic-datasource refresh skipped: " + t);
        }
        SpringCacheRefresher.refreshForClasses(event.classes());
        SpringScheduledRefresher.refreshForClasses(event.classes());
        SpringMessagingRefresher.refreshForClasses(event.classes());
        try {
            SpringXxlJobRefresher.refreshForClasses(event.classes());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] xxl-job refresh skipped: " + t);
        }
        try {
            SpringRocketMqRefresher.refreshForClasses(event.classes());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] rocketmq refresh skipped: " + t);
        }
        try {
            SpringOpenFeignRefresher.refreshForClasses(event.classes());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] openfeign refresh skipped: " + t);
        }
        try {
            SpringDubboRefresher.refreshForClasses(event.classes());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] dubbo refresh skipped: " + t);
        }
        try {
            SpringQuartzRefresher.refreshForClasses(event.classes());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] quartz refresh skipped: " + t);
        }
        try {
            SpringSaTokenRefresher.refreshForClasses(event.classes());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] sa-token refresh skipped: " + t);
        }
        try {
            SpringPowerJobRefresher.refreshForClasses(event.classes());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] powerjob refresh skipped: " + t);
        }
        try {
            SpringHibernateRefresher.refreshForClasses(event.classes());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] hibernate refresh skipped: " + t);
        }
    }

    @Override
    public void onResourceChanged(ResourceChangedEvent event) {
        if (!active) return;
        SpringConfigRefresher.refresh(event.paths());
        SpringXmlBeanRefresher.refresh(event.paths());
        try {
            SpringCacheRefresher.refreshMessageResources(event.paths());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] message resource refresh skipped: " + t);
        }
        try {
            SpringStaticResourceRefresher.refresh(event.paths());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] static resource refresh skipped: " + t);
        }
        try {
            SpringWebServerRefresher.refresh(event.paths());
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] web server port refresh skipped: " + t);
        }
    }

    @Override
    public void onClassFilesAdded(ClassFilesAddedEvent event) {
        if (!active) return;
        SpringNewBeanRegistrar.register(event.classNames());
    }

    @Override
    public void onClassFilesDeleted(ClassFilesDeletedEvent event) {
        if (!active) return;
        SpringBeanRefresher.removeForDeletedClasses(event.classNames());
    }
}
