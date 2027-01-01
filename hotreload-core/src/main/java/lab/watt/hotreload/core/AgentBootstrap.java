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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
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
        long totalStartNanos = System.nanoTime();
        try {
            long configStartNanos = System.nanoTime();
            HotReloadConfig config = HotReloadConfig.load();
            HotReloadLog.init(config.logLevel(), config.logFile());

            List<Path> watchRoots = resolveWatchRoots(config);
            // 类路径覆盖目录：纳入监听并触发重载，同时作为引擎 override 根（读类字节优先）
            List<Path> overrideRoots = new ArrayList<>();
            for (Path path : config.extraClasspath()) {
                if (addIfDirectory(overrideRoots, path)) {
                    addIfDirectory(watchRoots, path);
                }
            }
            // 外部资源目录：纳入监听，资源变化触发资源刷新流程
            for (Path path : config.watchResources()) {
                addIfDirectory(watchRoots, path);
            }
            FatJarSupport.PreparedFatJar fatJar = prepareFatJar(config);
            if (fatJar != null) {
                watchRoots.add(fatJar.classesRoot());
            }
            long configMs = elapsedMs(configStartNanos);
            HotReloadLog.info("HotReload " + HotReloadVersion.current() + " starting");
            JbrPrecheck.Result precheck = JbrPrecheck.run();
            for (JbrPrecheck.Warning warning : precheck.warnings()) {
                if (warning.level() == JbrPrecheck.Level.WARN) {
                    HotReloadLog.warn("[JBR预检][" + warning.code() + "] " + warning.message());
                } else {
                    HotReloadLog.info("[JBR预检][" + warning.code() + "] " + warning.message());
                }
            }
            boolean enhanced = precheck.enhanced();
            String runMode = precheck.runMode();
            HotReloadLog.info("class redefinition mode: " + (enhanced
                    ? "enhanced (JetBrains Runtime) / 运行模式=" + runMode
                    : "standard JDK (method body changes only) / 运行模式=" + runMode));
            StatusReporter.configure(config.statusFile(), enhanced ? "enhanced" : "standard",
                    runMode, precheck.warnings().stream()
                            .map(w -> w.level() + "/" + w.code() + ": " + w.message())
                            .toList());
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

            long pluginsStartNanos = System.nanoTime();
            PluginEnvironment environment = new PluginEnvironment(instrumentation, watchRoots, config.asMap());
            PluginManager plugins = new PluginManager(environment);
            plugins.init();
            long pluginsMs = elapsedMs(pluginsStartNanos);

            long watchStartNanos = System.nanoTime();
            RestartManager restartManager = new RestartManager(watchRoots, config.fastRestart());
            ReloadCoordinator currentCoordinator = new ReloadCoordinator(
                    config, new ClassRedefinitionEngine(instrumentation, watchRoots, overrideRoots), plugins,
                    restartManager, enhanced ? "enhanced" : "standard");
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
                startFatJarWatcher(fatJar, config, currentCoordinator, restartManager);
            }
            startDependencyWatcher(instrumentation, config);
            long watchMs = elapsedMs(watchStartNanos);

            long controlStartNanos = System.nanoTime();
            startControlServer(config, enhanced ? "enhanced" : "standard", runMode,
                    precheck.warnings().stream()
                            .map(w -> w.level() + "/" + w.code() + ": " + w.message())
                            .toList(), watchRoots);
            startLiveReloadServer(config, currentCoordinator);
            long controlMs = elapsedMs(controlStartNanos);

            long totalMs = elapsedMs(totalStartNanos);
            String startupTimings = "config=" + configMs + ",plugins=" + pluginsMs
                    + ",watch=" + watchMs + ",control=" + controlMs;
            HotReloadLog.info("startup timings: " + startupTimings + " (total=" + totalMs + "ms)");
            StatusReporter.setStartupTimings(startupTimings);
            Runtime.getRuntime().addShutdownHook(new Thread(AgentBootstrap::shutdown, "hotreload-shutdown"));
            HotReloadLog.info("HotReload started: save compiled classes to hot reload");
        } catch (Throwable t) {
            HotReloadLog.error("HotReload failed to start", t);
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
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
                                           ReloadCoordinator currentCoordinator,
                                           RestartManager restartManager) {
        try {
            FatJarWatcher jarWatcher = new FatJarWatcher(fatJar.jarPath(), fatJar.classesRoot(),
                    fatJar.snapshot(), config.debounceMillis(), currentCoordinator::onFileChange,
                    () -> restartManager.requestRestart("BOOT-INF/lib dependency jar changed in fat-jar"));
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
     * {@code runMode} 与 {@code warnings} 来自 JBR 预检，经 /status 暴露。
     */
    private static void startControlServer(HotReloadConfig config, String mode, String runMode,
                                           List<String> warnings, List<Path> watchRoots) {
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
                    }, config.controlToken(), coordinator, runMode, warnings);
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

    private static boolean addIfDirectory(Collection<Path> roots, Path path) {
        try {
            Path normalized = path.toAbsolutePath().normalize();
            if (Files.isDirectory(normalized)) {
                roots.add(normalized.toRealPath());
                return true;
            }
        } catch (Exception e) {
            HotReloadLog.debug("skip watch path " + path + ": " + e);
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
