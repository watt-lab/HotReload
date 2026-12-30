package lab.watt.hotreload.core;

import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.core.control.AgentControlServer;
import lab.watt.hotreload.core.control.LiveReloadServer;
import lab.watt.hotreload.core.deps.DependencyJarWatcher;
import lab.watt.hotreload.core.fatjar.FatJarSupport;
import lab.watt.hotreload.core.fatjar.FatJarWatcher;
import lab.watt.hotreload.core.plugin.PluginManager;
import lab.watt.hotreload.core.redefine.ClassRedefinitionEngine;
import lab.watt.hotreload.core.restart.RestartManager;
import lab.watt.hotreload.core.watch.DirectoryWatcher;

import java.io.File;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * agent 启动入口调用的引导类：读取配置、初始化插件、启动目录监听与重定义调度。
 */
public final class AgentBootstrap {

    private static final AtomicBoolean STARTED = new AtomicBoolean();
    private static volatile DirectoryWatcher watcher;
    private static volatile FatJarWatcher fatJarWatcher;
    private static volatile Path fatJarExtractDir;
    private static volatile ReloadCoordinator coordinator;
    private static volatile AgentControlServer controlServer;
    private static volatile LiveReloadServer liveReloadServer;
    private static volatile DependencyJarWatcher dependencyJarWatcher;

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
            FatJarSupport.PreparedFatJar fatJar = prepareFatJar(config);
            if (fatJar != null) {
                watchRoots.add(fatJar.classesRoot());
            }
            HotReloadLog.info("HotReload " + HotReloadVersion.current() + " starting");
            boolean enhanced = enhancedRedefinitionEnabled();
            HotReloadLog.info("class redefinition mode: " + (enhanced
                    ? "enhanced (JetBrains Runtime)" : "standard JDK (method body changes only)"));
            StatusReporter.configure(config.statusFile(), enhanced ? "enhanced" : "standard");
            System.setProperty("hotreload.agent.loaded", "true");
            if (watchRoots.isEmpty()) {
                HotReloadLog.warn("no watch directory found: set -Dhotreload.watch=<dir> or add hotreload.properties");
            } else {
                HotReloadLog.info("watching " + watchRoots.size() + " director(ies): " + watchRoots);
            }
            if (fatJar != null) {
                HotReloadLog.info("Spring Boot fat-jar detected: " + fatJar.jarPath());
                HotReloadLog.info("extracted BOOT-INF/classes to " + fatJar.classesRoot()
                        + " (" + fatJar.snapshot().size() + " entry(ies))");
            } else {
                HotReloadLog.info("no Spring Boot fat-jar detected (no jar with BOOT-INF/classes on java.class.path); "
                        + "continuing with directory watch roots only");
            }

            PluginEnvironment environment = new PluginEnvironment(instrumentation, watchRoots, config.asMap());
            PluginManager plugins = new PluginManager(environment);
            plugins.init();

            ReloadCoordinator currentCoordinator = new ReloadCoordinator(
                    config, new ClassRedefinitionEngine(instrumentation, watchRoots), plugins,
                    new RestartManager(watchRoots, config.fastRestart()));
            coordinator = currentCoordinator;
            List<Path> directoryRoots = new ArrayList<>(watchRoots);
            if (fatJar != null) {
                // 解压目录由 FatJarWatcher 负责回放并发出事件，避免与 DirectoryWatcher 重复监听
                directoryRoots.remove(fatJar.classesRoot());
            }
            if (!directoryRoots.isEmpty()) {
                watcher = new DirectoryWatcher(directoryRoots, currentCoordinator::onFileChange);
                watcher.start();
            }
            if (fatJar != null) {
                startFatJarWatcher(fatJar, config, currentCoordinator);
            }
            startDependencyWatcher(instrumentation, config);
            startControlServer(config, enhanced ? "enhanced" : "standard", watchRoots);
            startLiveReloadServer(config, currentCoordinator);
            Runtime.getRuntime().addShutdownHook(new Thread(AgentBootstrap::shutdown, "hotreload-shutdown"));
            HotReloadLog.info("HotReload started: save compiled classes to hot reload");
        } catch (Throwable t) {
            HotReloadLog.error("HotReload failed to start", t);
        }
    }

    /**
     * 检测并解压 Spring Boot fat-jar 的 BOOT-INF/classes 到临时目录；未检测到或失败返回 null。
     */
    private static FatJarSupport.PreparedFatJar prepareFatJar(HotReloadConfig config) {
        try {
            Optional<Path> detected = FatJarSupport.detect(
                    config.fatJarPath(), System.getProperty("java.class.path", ""));
            if (detected.isEmpty()) {
                return null;
            }
            Path jarPath = detected.get();
            Path extractDir = Files.createTempDirectory("hotreload-fatjar-");
            try {
                Map<String, FatJarSupport.EntrySnapshot> snapshot = FatJarSupport.extract(jarPath, extractDir);
                fatJarExtractDir = extractDir;
                return new FatJarSupport.PreparedFatJar(jarPath, extractDir, snapshot);
            } catch (IOException | RuntimeException e) {
                HotReloadLog.warn("failed to extract Spring Boot fat-jar " + jarPath + ": " + e, e);
                FatJarSupport.deleteRecursively(extractDir);
                return null;
            }
        } catch (IOException e) {
            HotReloadLog.warn("cannot create temp directory for Spring Boot fat-jar: " + e, e);
            return null;
        }
    }

    private static void startFatJarWatcher(FatJarSupport.PreparedFatJar fatJar,
                                           HotReloadConfig config,
                                           ReloadCoordinator currentCoordinator) {
        try {
            FatJarWatcher jarWatcher = new FatJarWatcher(fatJar.jarPath(), fatJar.classesRoot(),
                    fatJar.snapshot(), config.debounceMillis(), currentCoordinator::onFileChange);
            jarWatcher.start();
            fatJarWatcher = jarWatcher;
            HotReloadLog.info("watching Spring Boot fat-jar for rebuild: " + fatJar.jarPath());
        } catch (IOException e) {
            HotReloadLog.warn("failed to watch Spring Boot fat-jar " + fatJar.jarPath() + ": " + e, e);
        }
    }

    /**
     * 配置了 hotreload.deps-dir 时启动依赖 jar 监听：目录中新出现的 .jar 追加到 system class loader 搜索路径。
     */
    private static void startDependencyWatcher(Instrumentation instrumentation, HotReloadConfig config) {
        Path depsDir = config.depsDir();
        if (depsDir == null) {
            return;
        }
        try {
            DependencyJarWatcher depsWatcher = new DependencyJarWatcher(instrumentation, depsDir, config.debounceMillis());
            depsWatcher.start();
            dependencyJarWatcher = depsWatcher;
        } catch (RuntimeException e) {
            HotReloadLog.warn("failed to start dependency jar watcher for " + depsDir + ": " + e, e);
        }
    }

    /**
     * 配置了 hotreload.control-port (>0) 时启动本地 HTTP 控制接口；绑定失败仅 warn 并跳过，不影响 agent 主流程。
     */
    private static void startControlServer(HotReloadConfig config, String mode, List<Path> watchRoots) {
        int port = config.controlPort();
        if (port <= 0) {
            return;
        }
        try {
            AgentControlServer server = new AgentControlServer(port, HotReloadVersion.current(), mode,
                    watchRoots, config.statusFile(), () -> {
                        DirectoryWatcher current = watcher;
                        if (current == null) {
                            throw new IllegalStateException("directory watcher is not running");
                        }
                        current.rescanNow();
                    }, config.controlToken());
            server.start();
            controlServer = server;
            HotReloadLog.info("control endpoint listening on http://127.0.0.1:" + server.port());
        } catch (IOException | RuntimeException e) {
            HotReloadLog.warn("failed to start control endpoint on port " + port + ": " + e, e);
        }
    }

    /**
     * 配置了 hotreload.live-reload-port (>0) 时启动简单版 LiveReload 服务，并把刷新通知挂到资源变更 flush；
     * 绑定失败仅 warn 并跳过，不影响 agent 主流程。
     */
    private static void startLiveReloadServer(HotReloadConfig config, ReloadCoordinator currentCoordinator) {
        int port = config.liveReloadPort();
        if (port <= 0) {
            return;
        }
        try {
            LiveReloadServer server = new LiveReloadServer(port);
            server.start();
            liveReloadServer = server;
            currentCoordinator.setResourceChangedListener(server::notifyReload);
            HotReloadLog.info("live reload listening on http://127.0.0.1:" + server.port()
                    + " (add <script src=\"http://127.0.0.1:" + server.port() + "/livereload.js\"></script> to HTML)");
        } catch (IOException | RuntimeException e) {
            HotReloadLog.warn("failed to start live reload endpoint on port " + port + ": " + e, e);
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
        AgentControlServer currentControlServer = controlServer;
        controlServer = null;
        if (currentControlServer != null) {
            currentControlServer.close();
        }
        LiveReloadServer currentLiveReloadServer = liveReloadServer;
        liveReloadServer = null;
        if (currentLiveReloadServer != null) {
            currentLiveReloadServer.close();
        }
        DependencyJarWatcher currentDepsWatcher = dependencyJarWatcher;
        dependencyJarWatcher = null;
        if (currentDepsWatcher != null) {
            currentDepsWatcher.close();
        }
        FatJarWatcher currentFatJarWatcher = fatJarWatcher;
        fatJarWatcher = null;
        if (currentFatJarWatcher != null) {
            currentFatJarWatcher.close();
        }
        DirectoryWatcher currentWatcher = watcher;
        if (currentWatcher != null) {
            currentWatcher.close();
        }
        ReloadCoordinator currentCoordinator = coordinator;
        if (currentCoordinator != null) {
            currentCoordinator.close();
        }
        Path extractDir = fatJarExtractDir;
        fatJarExtractDir = null;
        if (extractDir != null) {
            FatJarSupport.deleteRecursively(extractDir);
        }
    }
}
