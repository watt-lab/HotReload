package lab.watt.hotreload.core.plugin;

import lab.watt.hotreload.api.ClassesRedefinedEvent;
import lab.watt.hotreload.api.ClassFilesAddedEvent;
import lab.watt.hotreload.api.ClassFilesDeletedEvent;
import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.api.ReloadPlugin;
import lab.watt.hotreload.api.ResourceChangedEvent;
import lab.watt.hotreload.core.HotReloadConfig;
import lab.watt.hotreload.core.HotReloadLog;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 插件管理：通过 ServiceLoader 发现 ReloadPlugin 实现，回调异常只记录不断链路。
 *
 * <p>支持 {@code hotreload.disabled-plugins} 按插件名（大小写不敏感）禁用插件：
 * 被禁用的插件不执行 {@link ReloadPlugin#init(PluginEnvironment)}，也不接收任何事件回调；
 * 未知插件名忽略并记录 debug 日志。</p>
 */
public final class PluginManager {

    private static final String KEY_DISABLED_PLUGINS = "hotreload.disabled-plugins";

    private final PluginEnvironment environment;
    private final List<ReloadPlugin> plugins = new ArrayList<>();
    private final List<ReloadPlugin> candidates;
    private final Set<String> disabledPlugins;
    /** 单次重载的插件耗时回调（coordinator 注入）；null 表示不采集。 */
    private volatile BiConsumer<String, Long> pluginTimingSink;

    public PluginManager(PluginEnvironment environment) {
        this(environment, null, null);
    }

    /**
     * 测试用：指定候选插件集合，禁用集合仍从环境配置 / HotReloadConfig 解析。
     */
    public PluginManager(PluginEnvironment environment, List<ReloadPlugin> candidates) {
        this(environment, candidates, null);
    }

    /**
     * 测试用：指定候选插件集合与禁用集合；disabledPlugins 为 null 时按配置解析。
     */
    PluginManager(PluginEnvironment environment, List<ReloadPlugin> candidates, Set<String> disabledPlugins) {
        this.environment = environment;
        this.candidates = candidates == null ? null : List.copyOf(candidates);
        this.disabledPlugins = disabledPlugins == null
                ? resolveDisabledPlugins(environment)
                : normalizeDisabledPlugins(disabledPlugins);
    }

    public void init() {
        List<String> seenNames = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        if (candidates != null) {
            for (ReloadPlugin plugin : candidates) {
                if (plugin != null) {
                    register(plugin, seenNames, skipped);
                }
            }
        } else {
            ServiceLoader<ReloadPlugin> loader = ServiceLoader.load(ReloadPlugin.class,
                    PluginManager.class.getClassLoader());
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
                register(plugin, seenNames, skipped);
            }
        }
        for (String disabled : disabledPlugins) {
            if (!seenNames.contains(disabled)) {
                HotReloadLog.debug("disabled plugin not found (ignored): " + disabled);
            }
        }
        if (!skipped.isEmpty()) {
            HotReloadLog.info("plugins disabled by " + KEY_DISABLED_PLUGINS + ": " + skipped);
        }
        HotReloadLog.debug("plugins loaded: " + plugins.size());
    }

    private void register(ReloadPlugin plugin, List<String> seenNames, List<String> skipped) {
        String name = normalizeName(safeName(plugin));
        seenNames.add(name);
        if (disabledPlugins.contains(name)) {
            skipped.add(name);
            HotReloadLog.info("plugin disabled: " + name);
            return;
        }
        plugins.add(plugin);
        try {
            plugin.init(environment);
            HotReloadLog.info("plugin initialized: " + name);
        } catch (Throwable t) {
            HotReloadLog.warn("plugin " + name + " init failed: " + t, t);
        }
    }

    private static String safeName(ReloadPlugin plugin) {
        try {
            return plugin.name();
        } catch (Throwable t) {
            HotReloadLog.warn("plugin name() failed: " + t, t);
            return "";
        }
    }

    private static String normalizeName(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    private static Set<String> resolveDisabledPlugins(PluginEnvironment environment) {
        if (environment != null && environment.properties() != null
                && environment.properties().containsKey(KEY_DISABLED_PLUGINS)) {
            return HotReloadConfig.parseDisabledPluginNames(environment.properties().get(KEY_DISABLED_PLUGINS));
        }
        return HotReloadConfig.load().disabledPlugins();
    }

    private static Set<String> normalizeDisabledPlugins(Collection<String> disabledPlugins) {
        if (disabledPlugins == null || disabledPlugins.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String name : disabledPlugins) {
            String value = normalizeName(name);
            if (!value.isEmpty()) {
                normalized.add(value);
            }
        }
        return normalized.isEmpty() ? Set.of() : Collections.unmodifiableSet(normalized);
    }

    /**
     * 设置单次重载的插件耗时回调（插件名，耗时毫秒）：coordinator 在 flush 期间注入，
     * 回调内不应阻塞或抛异常；null 清除。
     */
    public void setPluginTimingSink(BiConsumer<String, Long> sink) {
        this.pluginTimingSink = sink;
    }

    public List<ReloadPlugin> plugins() {
        return List.copyOf(plugins);
    }

    public void fireClassesRedefined(ClassesRedefinedEvent event) {
        for (ReloadPlugin plugin : plugins) {
            firePlugin(plugin, plugin::onClassesRedefined, event);
        }
    }

    public void fireResourceChanged(ResourceChangedEvent event) {
        for (ReloadPlugin plugin : plugins) {
            firePlugin(plugin, plugin::onResourceChanged, event);
        }
    }

    public void fireClassFilesAdded(ClassFilesAddedEvent event) {
        for (ReloadPlugin plugin : plugins) {
            firePlugin(plugin, plugin::onClassFilesAdded, event);
        }
    }

    public void fireClassFilesDeleted(ClassFilesDeletedEvent event) {
        for (ReloadPlugin plugin : plugins) {
            firePlugin(plugin, plugin::onClassFilesDeleted, event);
        }
    }

    /**
     * 单个插件回调：异常隔离，同时按 {@link #pluginTimingSink} 记录耗时（纳秒→毫秒）。
     */
    private <T> void firePlugin(ReloadPlugin plugin, Consumer<T> action, T event) {
        long startNanos = System.nanoTime();
        try {
            action.accept(event);
        } catch (Throwable t) {
            HotReloadLog.warn("plugin " + safeName(plugin) + " callback failed: " + t, t);
        } finally {
            BiConsumer<String, Long> sink = pluginTimingSink;
            if (sink != null) {
                try {
                    sink.accept(plugin.name(), System.nanoTime() - startNanos);
                } catch (Throwable ignored) {
                    // 耗时回调自身异常不影响插件链路
                }
            }
        }
    }
}
