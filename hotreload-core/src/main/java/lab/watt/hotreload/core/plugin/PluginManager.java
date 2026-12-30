package lab.watt.hotreload.core.plugin;

import lab.watt.hotreload.api.ClassesRedefinedEvent;
import lab.watt.hotreload.api.ClassFilesAddedEvent;
import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.api.ReloadPlugin;
import lab.watt.hotreload.api.ResourceChangedEvent;
import lab.watt.hotreload.core.HotReloadLog;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

/**
 * 插件管理：通过 ServiceLoader 发现 ReloadPlugin 实现，回调异常只记录不断链路。
 */
public final class PluginManager {

    private final PluginEnvironment environment;
    private final List<ReloadPlugin> plugins = new ArrayList<>();

    public PluginManager(PluginEnvironment environment) {
        this.environment = environment;
    }

    public void init() {
        ServiceLoader<ReloadPlugin> loader = ServiceLoader.load(ReloadPlugin.class, PluginManager.class.getClassLoader());
        Iterator<ReloadPlugin> iterator = loader.iterator();
        while (true) {
            ReloadPlugin plugin;
            try {
                if (!iterator.hasNext()) {
                    break;
                }
                plugin = iterator.next();
            } catch (ServiceConfigurationError e) {
                HotReloadLog.warn("failed to load plugin: " + e);
                continue;
            }
            plugins.add(plugin);
            try {
                plugin.init(environment);
                HotReloadLog.info("plugin initialized: " + plugin.name());
            } catch (Throwable t) {
                HotReloadLog.warn("plugin " + plugin.name() + " init failed: " + t, t);
            }
        }
        HotReloadLog.debug("plugins loaded: " + plugins.size());
    }

    public List<ReloadPlugin> plugins() {
        return List.copyOf(plugins);
    }

    public void fireClassesRedefined(ClassesRedefinedEvent event) {
        for (ReloadPlugin plugin : plugins) {
            try {
                plugin.onClassesRedefined(event);
            } catch (Throwable t) {
                HotReloadLog.warn("plugin " + plugin.name() + " onClassesRedefined failed: " + t, t);
            }
        }
    }

    public void fireResourceChanged(ResourceChangedEvent event) {
        for (ReloadPlugin plugin : plugins) {
            try {
                plugin.onResourceChanged(event);
            } catch (Throwable t) {
                HotReloadLog.warn("plugin " + plugin.name() + " onResourceChanged failed: " + t, t);
            }
        }
    }

    public void fireClassFilesAdded(ClassFilesAddedEvent event) {
        for (ReloadPlugin plugin : plugins) {
            try {
                plugin.onClassFilesAdded(event);
            } catch (Throwable t) {
                HotReloadLog.warn("plugin " + plugin.name() + " onClassFilesAdded failed: " + t, t);
            }
        }
    }
}
