package lab.watt.hotreload.core;

import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.core.plugin.PluginManager;
import lab.watt.hotreload.core.redefine.ClassRedefinitionEngine;
import lab.watt.hotreload.core.watch.DirectoryWatcher;

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * agent 启动入口调用的引导类：读取配置、初始化插件、启动目录监听与重定义调度。
 */
public final class AgentBootstrap {

    private static final AtomicBoolean STARTED = new AtomicBoolean();
    private static volatile DirectoryWatcher watcher;
    private static volatile ReloadCoordinator coordinator;

    private AgentBootstrap() {
    }

    public static void start(Instrumentation instrumentation) {
        if (!STARTED.compareAndSet(false, true)) {
            return;
        }
        try {
            HotReloadConfig config = HotReloadConfig.load();
            HotReloadLog.init(config.logLevel(), config.logFile());

            List<Path> watchRoots = resolveWatchRoots(config);
            HotReloadLog.info("HotReload " + HotReloadVersion.current() + " starting");
            HotReloadLog.info("class redefinition mode: " + (enhancedRedefinitionEnabled()
                    ? "enhanced (JetBrains Runtime)" : "standard JDK (method body changes only)"));
            if (watchRoots.isEmpty()) {
                HotReloadLog.warn("no watch directory found: set -Dhotreload.watch=<dir> or add hotreload.properties");
            } else {
                HotReloadLog.info("watching " + watchRoots.size() + " director(ies): " + watchRoots);
            }

            PluginEnvironment environment = new PluginEnvironment(instrumentation, watchRoots, config.asMap());
            PluginManager plugins = new PluginManager(environment);
            plugins.init();

            coordinator = new ReloadCoordinator(config, new ClassRedefinitionEngine(instrumentation, watchRoots), plugins);
            if (!watchRoots.isEmpty()) {
                watcher = new DirectoryWatcher(watchRoots, coordinator::onFileChange);
                watcher.start();
            }
            Runtime.getRuntime().addShutdownHook(new Thread(AgentBootstrap::shutdown, "hotreload-shutdown"));
            HotReloadLog.info("HotReload started: save compiled classes to hot reload");
        } catch (Throwable t) {
            HotReloadLog.error("HotReload failed to start", t);
        }
    }

    private static List<Path> resolveWatchRoots(HotReloadConfig config) {
        Set<Path> roots = new LinkedHashSet<>();
        for (Path path : config.resolveWatchPaths()) {
            addIfDirectory(roots, path);
        }
        if (config.autoWatchClasspath()) {
            String classpath = System.getProperty("java.class.path", "");
            for (String entry : classpath.split(Pattern.quote(File.pathSeparator))) {
                if (entry.isBlank()) {
                    continue;
                }
                addIfDirectory(roots, Paths.get(entry));
            }
        }
        return new ArrayList<>(roots);
    }

    private static void addIfDirectory(Set<Path> roots, Path path) {
        try {
            Path normalized = path.toAbsolutePath().normalize();
            if (Files.isDirectory(normalized)) {
                roots.add(normalized.toRealPath());
            }
        } catch (Exception e) {
            HotReloadLog.debug("skip watch path " + path + ": " + e);
        }
    }

    private static boolean enhancedRedefinitionEnabled() {
        try {
            for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if (arg.contains("AllowEnhancedClassRedefinition")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return false;
    }

    private static void shutdown() {
        DirectoryWatcher currentWatcher = watcher;
        if (currentWatcher != null) {
            currentWatcher.close();
        }
        ReloadCoordinator currentCoordinator = coordinator;
        if (currentCoordinator != null) {
            currentCoordinator.close();
        }
    }
}
