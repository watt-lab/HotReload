package lab.watt.hotreload.core;

import lab.watt.hotreload.api.ClassesRedefinedEvent;
import lab.watt.hotreload.api.ClassFilesAddedEvent;
import lab.watt.hotreload.api.ClassFilesDeletedEvent;
import lab.watt.hotreload.api.ResourceChangedEvent;
import lab.watt.hotreload.core.plugin.PluginManager;
import lab.watt.hotreload.core.redefine.ClassRedefinitionEngine;
import lab.watt.hotreload.core.redefine.EnumConstantRefresher;
import lab.watt.hotreload.core.redefine.JdkCacheRefresher;
import lab.watt.hotreload.core.redefine.RedefinitionResult;
import lab.watt.hotreload.core.redefine.RedefinitionResult.Outcome;
import lab.watt.hotreload.core.redefine.StaticFieldRefresher;
import lab.watt.hotreload.core.restart.RestartManager;
import lab.watt.hotreload.core.watch.FileChange;
import lab.watt.hotreload.core.watch.FileChangeKind;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 把文件事件聚合成一批再处理：class 文件进重定义引擎，其它资源交给插件。
 *
 * <p>可选配置 {@code hotreload.build-marker}：轮询该 marker 文件的 mtime/size，检测到更新时立即结束防抖并
 * flush 当前 pending 变更；若 marker 先于文件事件到达，则在短暂窗口内记住该信号，后续收到变更时立即 flush。</p>
 */
public final class ReloadCoordinator implements AutoCloseable {

    private static final long MARKER_POLL_INTERVAL_MILLIS = 50L;

    private final long debounceMillis;
    private final ClassRedefinitionEngine engine;
    private final PluginManager plugins;
    private final RestartManager restartManager;
    private final StaticFieldRefresher staticFieldRefresher;
    private final EnumConstantRefresher enumConstantRefresher;
    private final ScheduledExecutorService scheduler;
    private final Path buildMarker;
    private final Set<String> pendingClasses = new LinkedHashSet<>();
    private final Set<String> pendingClassCreates = new LinkedHashSet<>();
    private final Set<String> pendingClassDeletes = new LinkedHashSet<>();
    private final Set<Path> pendingResources = new LinkedHashSet<>();
    private final Object lock = new Object();
    private volatile Runnable resourceChangedListener;
    private ScheduledFuture<?> scheduledFlush;
    private long lastPendingFileModified;
    private MarkerStamp lastMarkerStamp;
    private boolean markerPending;
    private long markerObservedAtMillis;
    private long markerFileModifiedMillis;

    public ReloadCoordinator(HotReloadConfig config, ClassRedefinitionEngine engine, PluginManager plugins) {
        this(config, engine, plugins, null);
    }

    public ReloadCoordinator(HotReloadConfig config, ClassRedefinitionEngine engine, PluginManager plugins,
                             RestartManager restartManager) {
        this.debounceMillis = config.debounceMillis();
        this.engine = engine;
        this.plugins = plugins;
        this.restartManager = restartManager;
        this.staticFieldRefresher = new StaticFieldRefresher(engine.watchRoots(), config.resetStatics());
        this.enumConstantRefresher = new EnumConstantRefresher(engine.watchRoots());
        this.buildMarker = config.buildMarkerPath();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "hotreload-dispatcher");
            thread.setDaemon(true);
            return thread;
        };
        this.scheduler = Executors.newSingleThreadScheduledExecutor(factory);
        if (buildMarker != null) {
            // 记录启动时的 marker 基线，避免旧 marker 触发一次多余 flush
            this.lastMarkerStamp = readMarkerStamp(buildMarker);
            try {
                scheduler.scheduleWithFixedDelay(this::pollBuildMarker,
                        MARKER_POLL_INTERVAL_MILLIS, MARKER_POLL_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
            } catch (RuntimeException e) {
                HotReloadLog.warn("cannot schedule build marker polling for " + buildMarker + ": " + e);
            }
        }
    }

    /**
     * 注册资源变更回调（如 LiveReload 刷新通知）：每次资源 flush 并通知插件后调用，异常被隔离。
     */
    public void setResourceChangedListener(Runnable listener) {
        this.resourceChangedListener = listener;
    }

    public void onFileChange(FileChange change) {
        Path path = change.path();
        if (buildMarker != null && buildMarker.equals(path.toAbsolutePath().normalize())) {
            // marker 文件本身不作为资源变更，仅用于触发立即 flush
            pollBuildMarker();
            return;
        }
        if (Files.isDirectory(path)) {
            // 目录自身 mtime 变化（如保存文件导致目录更新）不是资源变更，忽略
            return;
        }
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
                synchronized (lock) {
                    pendingClassDeletes.add(className);
                    recordChangeLocked(path);
                    scheduleFlushLocked();
                }
                return;
            }
            synchronized (lock) {
                if (change.kind() == FileChangeKind.CREATE) {
                    pendingClassCreates.add(className);
                }
                pendingClasses.add(className);
                recordChangeLocked(path);
                scheduleFlushLocked();
            }
            return;
        }

        if (isIgnoredResource(fileName)) {
            return;
        }
        synchronized (lock) {
            pendingResources.add(path);
            recordChangeLocked(path);
            scheduleFlushLocked();
        }
    }

    private void recordChangeLocked(Path path) {
        lastPendingFileModified = Math.max(lastPendingFileModified, lastModifiedMillis(path));
    }

    private static long lastModifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException | RuntimeException e) {
            return 0L;
        }
    }

    private void scheduleFlushLocked() {
        if (markerPending) {
            long sinceMarker = System.currentTimeMillis() - markerObservedAtMillis;
            long window = Math.max(debounceMillis * 2L, 100L);
            boolean markerAheadOfPending = markerFileModifiedMillis >= lastPendingFileModified;
            markerPending = false;
            if (sinceMarker <= window && markerAheadOfPending) {
                // marker 先于文件事件到达且比 pending 变更更新：无需再等防抖窗口
                scheduleImmediateFlushLocked();
                return;
            }
        }
        if (scheduledFlush != null && !scheduledFlush.isDone()) {
            return;
        }
        scheduleFlushLocked(debounceMillis);
    }

    private void scheduleImmediateFlushLocked() {
        if (scheduledFlush != null) {
            scheduledFlush.cancel(false);
        }
        scheduleFlushLocked(0L);
    }

    private void scheduleFlushLocked(long delayMillis) {
        try {
            scheduledFlush = scheduler.schedule(this::flush, delayMillis, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            scheduledFlush = null;
            HotReloadLog.debug("cannot schedule flush: " + e);
        }
    }

    private boolean hasPendingLocked() {
        return !pendingClasses.isEmpty()
                || !pendingClassCreates.isEmpty()
                || !pendingClassDeletes.isEmpty()
                || !pendingResources.isEmpty();
    }

    /**
     * 轮询 build marker 文件：mtime/size 变化时，若已有 pending 变更则立即 flush；
     * 否则记录 marker 信号，供随后到达的文件事件在窗口内立即 flush。包内可见，供测试确定性调用。
     */
    void pollBuildMarker() {
        Path marker = buildMarker;
        if (marker == null) {
            return;
        }
        MarkerStamp stamp = readMarkerStamp(marker);
        synchronized (lock) {
            if (stamp == null) {
                lastMarkerStamp = null;
                return;
            }
            if (stamp.equals(lastMarkerStamp)) {
                return;
            }
            lastMarkerStamp = stamp;
            if (hasPendingLocked()) {
                markerPending = false;
                HotReloadLog.info("build marker updated, flushing pending changes immediately: " + marker);
                scheduleImmediateFlushLocked();
            } else {
                markerPending = true;
                markerObservedAtMillis = System.currentTimeMillis();
                markerFileModifiedMillis = stamp.modifiedMillis();
            }
        }
    }

    private static MarkerStamp readMarkerStamp(Path marker) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(marker, BasicFileAttributes.class);
            if (!attrs.isRegularFile()) {
                return null;
            }
            return new MarkerStamp(attrs.lastModifiedTime(), attrs.size());
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private void flush() {
        Set<String> classes;
        Set<String> createdClassFiles;
        Set<String> deletedClassFiles;
        Set<Path> resources;
        synchronized (lock) {
            classes = new LinkedHashSet<>(pendingClasses);
            createdClassFiles = new LinkedHashSet<>(pendingClassCreates);
            deletedClassFiles = new LinkedHashSet<>(pendingClassDeletes);
            resources = new LinkedHashSet<>(pendingResources);
            pendingClasses.clear();
            pendingClassCreates.clear();
            pendingClassDeletes.clear();
            pendingResources.clear();
            scheduledFlush = null;
            lastPendingFileModified = 0L;
        }
        Set<String> redefinedNames = new LinkedHashSet<>();
        List<String> failed = new ArrayList<>();
        List<String> failureHints = new ArrayList<>();
        List<Outcome> outcomes = List.of();
        if (!classes.isEmpty()) {
            RedefinitionResult result = engine.redefine(classes);
            for (Class<?> cls : result.redefined()) {
                redefinedNames.add(cls.getName());
            }
            failed.addAll(result.failed());
            failureHints.addAll(result.failureHints());
            outcomes = deriveOutcomes(classes, result);
            logOutcomes(outcomes);
            if (!result.redefined().isEmpty()) {
                HotReloadLog.info("hot reloaded " + result.redefined().size() + " class(es): "
                        + classNames(result.redefined()));
                // 类重定义后处理静态字段初始值与枚举常量
                staticFieldRefresher.refresh(result.redefined());
                enumConstantRefresher.refresh(result.redefined());
                // 清理以 Class 为 key 的 JDK 内置缓存（Introspector / ObjectStreamClass / Proxy）
                JdkCacheRefresher.refresh(result.redefined());
                plugins.fireClassesRedefined(new ClassesRedefinedEvent(result.redefined()));
            }
            // 失败且命中「必须重启」类提示时触发应用内快速重启（内部异步，不阻塞调度线程）
            if (restartManager != null && RestartManager.requiresRestart(result)) {
                restartManager.onRestartRequired(result);
            }
        }
        createdClassFiles.removeAll(redefinedNames);
        if (!createdClassFiles.isEmpty()) {
            HotReloadLog.info("new class file(s): " + createdClassFiles);
            plugins.fireClassFilesAdded(new ClassFilesAddedEvent(new ArrayList<>(createdClassFiles)));
        }
        if (!deletedClassFiles.isEmpty()) {
            HotReloadLog.debug("class file(s) deleted: " + deletedClassFiles);
            plugins.fireClassFilesDeleted(new ClassFilesDeletedEvent(new ArrayList<>(deletedClassFiles)));
        }
        List<String> resourceNames = new ArrayList<>();
        if (!resources.isEmpty()) {
            List<Path> paths = new ArrayList<>(resources);
            for (Path path : paths) {
                Path name = path.getFileName();
                resourceNames.add(name == null ? path.toString() : name.toString());
            }
            HotReloadLog.info("resource(s) changed: " + paths);
            plugins.fireResourceChanged(new ResourceChangedEvent(paths));
            Runnable listener = resourceChangedListener;
            if (listener != null) {
                try {
                    listener.run();
                } catch (Throwable t) {
                    HotReloadLog.warn("resource change listener failed: " + t, t);
                }
            }
        }
        if (!redefinedNames.isEmpty() || !resourceNames.isEmpty() || !failed.isEmpty()) {
            StatusReporter.report(new ArrayList<>(redefinedNames), resourceNames, failed, failureHints, outcomes);
        }
    }

    private static void logOutcomes(List<Outcome> outcomes) {
        if (outcomes.isEmpty()) {
            return;
        }
        boolean rejected = false;
        StringBuilder sb = new StringBuilder();
        for (Outcome outcome : outcomes) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(outcome);
            if (RedefinitionResult.OUTCOME_REJECTED.equals(outcome.status())) {
                rejected = true;
            }
        }
        String line = "reload outcomes: " + sb;
        if (rejected) {
            HotReloadLog.warn(line);
        } else {
            HotReloadLog.info(line);
        }
    }

    /**
     * 从重定义结果派生逐类 outcome 条目：优先使用引擎提供的 outcomes，缺失时由
     * redefined / skipped / failed / failureHints 派生，并补齐请求了但引擎未归类的类（视为 skipped）。
     */
    static List<Outcome> deriveOutcomes(Set<String> requested, RedefinitionResult result) {
        List<Outcome> outcomes = new ArrayList<>();
        Set<String> covered = new LinkedHashSet<>();

        Set<String> appliedNames = new LinkedHashSet<>();
        for (Class<?> cls : result.redefined()) {
            if (cls != null) {
                appliedNames.add(cls.getName());
            }
        }
        Map<String, String> failureByClass = new LinkedHashMap<>();
        for (String failure : safe(result.failed())) {
            String[] parsed = splitEntry(failure);
            String name = parsed != null ? parsed[0] : failure;
            String reason = parsed != null ? parsed[1] : "";
            failureByClass.putIfAbsent(name, reason);
        }
        Map<String, String> hintsByClass = new LinkedHashMap<>();
        for (String hint : safe(result.failureHints())) {
            String[] parsed = splitEntry(hint);
            if (parsed != null) {
                hintsByClass.putIfAbsent(parsed[0], parsed[1]);
            }
        }
        Set<String> skippedNames = new LinkedHashSet<>();
        for (String name : safe(result.skipped())) {
            if (name != null && !name.isBlank()) {
                skippedNames.add(name.trim());
            }
        }

        if (result.outcomes() != null && !result.outcomes().isEmpty()) {
            for (Outcome outcome : result.outcomes()) {
                if (outcome == null) {
                    continue;
                }
                outcomes.add(outcome);
                if (outcome.className() != null) {
                    covered.add(outcome.className());
                }
            }
        } else {
            for (String name : requested) {
                Outcome outcome = outcomeFor(name, appliedNames, failureByClass, hintsByClass, skippedNames);
                outcomes.add(outcome);
                covered.add(name);
            }
            for (String name : appliedNames) {
                if (covered.add(name)) {
                    outcomes.add(new Outcome(name, RedefinitionResult.OUTCOME_APPLIED, "redefined"));
                }
            }
            for (String name : failureByClass.keySet()) {
                if (covered.add(name)) {
                    outcomes.add(new Outcome(name, RedefinitionResult.OUTCOME_REJECTED,
                            composeReason(failureByClass.get(name), hintsByClass.get(name))));
                }
            }
            for (String name : skippedNames) {
                if (covered.add(name)) {
                    outcomes.add(new Outcome(name, RedefinitionResult.OUTCOME_SKIPPED,
                            "skipped (not loaded, unchanged or unresolved)"));
                }
            }
        }
        for (String name : requested) {
            if (name != null && covered.add(name)) {
                outcomes.add(new Outcome(name, RedefinitionResult.OUTCOME_SKIPPED, "unchanged or not loaded"));
            }
        }
        return outcomes;
    }

    private static Outcome outcomeFor(String name, Set<String> appliedNames,
                                      Map<String, String> failureByClass,
                                      Map<String, String> hintsByClass,
                                      Set<String> skippedNames) {
        if (appliedNames.contains(name)) {
            return new Outcome(name, RedefinitionResult.OUTCOME_APPLIED, "redefined");
        }
        if (failureByClass.containsKey(name)) {
            return new Outcome(name, RedefinitionResult.OUTCOME_REJECTED,
                    composeReason(failureByClass.get(name), hintsByClass.get(name)));
        }
        if (skippedNames.contains(name)) {
            return new Outcome(name, RedefinitionResult.OUTCOME_SKIPPED,
                    "skipped (not loaded, unchanged or unresolved)");
        }
        return new Outcome(name, RedefinitionResult.OUTCOME_SKIPPED, "unchanged or not loaded");
    }

    /**
     * 解析形如 {@code className: reason} 或 {@code className (reason)} 的条目为 [className, reason]。
     */
    private static String[] splitEntry(String entry) {
        if (entry == null) {
            return null;
        }
        String trimmed = entry.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int colon = trimmed.indexOf(": ");
        if (colon <= 0) {
            colon = trimmed.indexOf(':');
        }
        if (colon > 0) {
            String name = trimmed.substring(0, colon).trim();
            String rest = trimmed.substring(colon + 1).trim();
            if (!name.isEmpty() && !name.contains(" ")) {
                return new String[]{name, rest};
            }
        }
        int space = trimmed.indexOf(' ');
        if (space > 0) {
            String name = trimmed.substring(0, space).trim();
            String rest = trimmed.substring(space + 1).trim();
            if (!name.isEmpty()) {
                return new String[]{name, rest};
            }
        }
        return new String[]{trimmed, ""};
    }

    private static String composeReason(String reason, String hint) {
        String cleanReason = sanitize(reason);
        String cleanHint = sanitize(hint);
        if (cleanReason.isEmpty()) {
            return cleanHint.isEmpty() ? "redefinition failed" : cleanHint;
        }
        if (cleanHint.isEmpty() || cleanReason.contains(cleanHint)) {
            return cleanReason;
        }
        return cleanReason + "；" + cleanHint;
    }

    private static String sanitize(String text) {
        if (text == null) {
            return "";
        }
        return text.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static <T> List<T> safe(List<T> values) {
        return values == null ? List.of() : values;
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

    private record MarkerStamp(FileTime modifiedTime, long size) {
        long modifiedMillis() {
            return modifiedTime.toMillis();
        }
    }
}
