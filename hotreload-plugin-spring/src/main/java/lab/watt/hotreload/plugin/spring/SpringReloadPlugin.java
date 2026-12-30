package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.api.ClassFilesAddedEvent;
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

    @Override
    public String name() {
        return "spring";
    }

    @Override
    public void init(PluginEnvironment environment) {
        try {
            Class.forName("org.springframework.context.ConfigurableApplicationContext", false,
                    SpringReloadPlugin.class.getClassLoader());
        } catch (Throwable t) {
            HotReloadLog.info("[spring] Spring is not on the classpath, plugin inactive");
            return;
        }
        SpringInstrumentation.install(environment.instrumentation());
    }

    @Override
    public void onClassesRedefined(ClassesRedefinedEvent event) {
        SpringBeanRefresher.refreshForClasses(event.classes());
    }

    @Override
    public void onResourceChanged(ResourceChangedEvent event) {
        SpringConfigRefresher.refresh(event.paths());
    }

    @Override
    public void onClassFilesAdded(ClassFilesAddedEvent event) {
        SpringNewBeanRegistrar.register(event.classNames());
    }
}