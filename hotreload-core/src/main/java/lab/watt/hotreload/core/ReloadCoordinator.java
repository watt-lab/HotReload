package lab.watt.hotreload.core;

import lab.watt.hotreload.api.ClassesRedefinedEvent;
import lab.watt.hotreload.api.ClassFilesAddedEvent;
import lab.watt.hotreload.api.ResourceChangedEvent;
import lab.watt.hotreload.core.plugin.PluginManager;
import lab.watt.hotreload.core.redefine.ClassRedefinitionEngine;
import lab.watt.hotreload.core.redefine.RedefinitionResult;
import lab.watt.hotreload.core.watch.FileChange;
import lab.watt.hotreload.core.watch.FileChangeKind;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 把文件事件聚合成一批再处理：class 文件进重定义引擎，其它资源交给插件。
 */
public final class ReloadCoordinator implements AutoCloseable {

    private final long debounceMillis;
    private final ClassRedefinitionEngine engine;
    private final PluginManager plugins;
    private final ScheduledExecutorService scheduler;
    private final Set<String> pendingClasses = new LinkedHashSet<>();
    private final Set<String> pendingClassCreates = new LinkedHashSet<>();
    private final Set<Path> pendingResources = new LinkedHashSet<>();
    private final Object lock = new Object();
    private ScheduledFuture<?> scheduledFlush;

    public ReloadCoordinator(HotReloadConfig config, ClassRedefinitionEngine engine, PluginManager plugins) {
        this.debounceMillis = config.debounceMillis();
        this.engine = engine;
        this.plugins = plugins;
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "hotreload-dispatcher");
            thread.setDaemon(true);
            return thread;
        };
        this.scheduler = Executors.newSingleThreadScheduledExecutor(factory);
    }

    public void onFileChange(FileChange change) {
        Path path = change.path();
        Path fileNamePath = path.getFileName();
        String fileName = fileNamePath == null ? "" : fileNamePath.toString();

        if (fileName.endsWith(".class")) {
            if (fileName.equals("module-info.class")) {
                return;
            }
            String className = toClassName(change.root(), path);
            if (className == null) {
                return;
            }
            if (change.kind() == FileChangeKind.DELETE) {
                HotReloadLog.debug("class file deleted (JVM cannot unload classes, ignored): " + className);
                return;
            }
            synchronized (lock) {
                if (change.kind() == FileChangeKind.CREATE) {
                    pendingClassCreates.add(className);
                }
                pendingClasses.add(className);
                scheduleFlushLocked();
            }
            return;
        }

        if (isIgnoredResource(fileName)) {
            return;
        }
        synchronized (lock) {
            pendingResources.add(path);
            scheduleFlushLocked();
        }
    }

    private void scheduleFlushLocked() {
        if (scheduledFlush != null && !scheduledFlush.isDone()) {
            return;
        }
        scheduledFlush = scheduler.schedule(this::flush, debounceMillis, TimeUnit.MILLISECONDS);
    }

    private void flush() {
        Set<String> classes;
        Set<String> createdClassFiles;
        Set<Path> resources;
        synchronized (lock) {
            classes = new LinkedHashSet<>(pendingClasses);
            createdClassFiles = new LinkedHashSet<>(pendingClassCreates);
            resources = new LinkedHashSet<>(pendingResources);
            pendingClasses.clear();
            pendingClassCreates.clear();
            pendingResources.clear();
            scheduledFlush = null;
        }
        Set<String> redefinedNames = new LinkedHashSet<>();
        if (!classes.isEmpty()) {
            RedefinitionResult result = engine.redefine(classes);
            for (Class<?> cls : result.redefined()) {
                redefinedNames.add(cls.getName());
            }
            if (!result.redefined().isEmpty()) {
                HotReloadLog.info("hot reloaded " + result.redefined().size() + " class(es): "
                        + classNames(result.redefined()));
                plugins.fireClassesRedefined(new ClassesRedefinedEvent(result.redefined()));
            }
        }
        createdClassFiles.removeAll(redefinedNames);
        if (!createdClassFiles.isEmpty()) {
            HotReloadLog.info("new class file(s): " + createdClassFiles);
            plugins.fireClassFilesAdded(new ClassFilesAddedEvent(new ArrayList<>(createdClassFiles)));
        }
        if (!resources.isEmpty()) {
            List<Path> paths = new ArrayList<>(resources);
            HotReloadLog.info("resource(s) changed: " + paths);
            plugins.fireResourceChanged(new ResourceChangedEvent(paths));
        }
    }

    private static String classNames(List<Class<?>> classes) {
        List<String> names = new ArrayList<>(classes.size());
        for (Class<?> cls : classes) {
            names.add(cls.getName());
        }
        return String.join(", ", names);
    }

    private static String toClassName(Path root, Path path) {
        if (root == null || !path.startsWith(root)) {
            return null;
        }
        String relative = root.relativize(path).toString().replace('\\', '/');
        if (!relative.endsWith(".class") || relative.startsWith("..")) {
            return null;
        }
        return relative.substring(0, relative.length() - ".class".length()).replace('/', '.');
    }

    private static boolean isIgnoredResource(String fileName) {
        return fileName.isEmpty()
                || fileName.startsWith(".")
                || fileName.endsWith("~")
                || fileName.endsWith(".tmp")
                || fileName.endsWith(".swp")
                || fileName.endsWith(".swo");
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
