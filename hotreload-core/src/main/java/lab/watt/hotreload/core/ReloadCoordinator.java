package lab.watt.hotreload.core;

import lab.watt.hotreload.api.ClassesRedefinedEvent;
import lab.watt.hotreload.api.RestartRequestBus;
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
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 把文件事件聚合成一批再处理：class 文件进重定义引擎，其它资源交给插件。
 *
 * <p>可选配置 {@code hotreload.build-marker}：轮询该 marker 文件的 mtime/size，检测到更新时立即结束防抖并
 * flush 当前 pending 变更；若 marker 先于文件事件到达，则在短暂窗口内记住该信号，后续收到变更时立即 flush。</p>
 */
public class ReloadCoordinator implements AutoCloseable {

    private static final long MARKER_POLL_INTERVAL_MILLIS = 50L;

    /** 慢重载提示：单次总耗时达到该毫秒数即提示（仅增强模式）。 */
    static final long SLOW_RELOAD_HINT_MS = 3000L;
    /** 慢重载提示：连续多轮变慢的判定轮数（每轮均不低于上一轮的 1.2 倍且不低于 1000ms）。 */
    static final int SLOW_RELOAD_TREND_ROUNDS = 3;
    /** 慢重载提示的最小间隔毫秒数，避免连续提示刷屏。 */
    static final long SLOW_RELOAD_HINT_INTERVAL_MS = 60_000L;

    private final long debounceMillis;
    private final ClassRedefinitionEngine engine;
    private final PluginManager plugins;
    private final RestartManager restartManager;
    private final StaticFieldRefresher staticFieldRefresher;
    private final EnumConstantRefresher enumConstantRefresher;
    private final ScheduledExecutorService scheduler;
    /** 卡顿 watchdog 专用调度器：重载超时输出一次全线程栈，与重载调度线程隔离。 */
    private final ScheduledExecutorService watchdogScheduler;
    private final Path buildMarker;
    private final Set<String> pendingClasses = new LinkedHashSet<>();
    private final Set<String> pendingClassCreates = new LinkedHashSet<>();
    private final Set<String> pendingClassDeletes = new LinkedHashSet<>();
    private final Set<Path> pendingResources = new LinkedHashSet<>();
    private final Object lock = new Object();
    private volatile Runnable resourceChangedListener;
    private ScheduledFuture<?> scheduledFlush;
    private long lastPendingFileModified;
    /** 首个 pending 变更的时间戳（毫秒），用于计算防抖等待耗时；flush 排空后归零。 */
    private long pendingSinceMillis;
    private MarkerStamp lastMarkerStamp;
    private boolean markerPending;
    private long markerObservedAtMillis;
    private long markerFileModifiedMillis;
    /** 已完成的 flush 轮次计数：每次 flush 结束时递增，供 awaitReloadComplete 等待。 */
    private final AtomicLong reloadGeneration = new AtomicLong();
    /** 最近一轮 flush 的概要，await 返回时读取。 */
    private volatile FlushSummary lastSummary = FlushSummary.EMPTY;
    private final long stallTimeoutMs;
    private final boolean perfLog;
    private final long slowPluginThresholdMs;
    private final String redefinitionMode;
    /** 最近一次重载的分阶段耗时（供 /status 与测试读取）。 */
    private volatile ReloadTimings lastTimings = ReloadTimings.empty();
    /** 最近若干轮重载总耗时（毫秒），用于检测连续变慢趋势。 */
    private final Deque<Long> recentTotalMs = new ArrayDeque<>(8);
    private volatile long lastSlowHintAtMillis;

    public ReloadCoordinator(HotReloadConfig config, ClassRedefinitionEngine engine, PluginManager plugins) {
        this(config, engine, plugins, null);
    }

    public ReloadCoordinator(HotReloadConfig config, ClassRedefinitionEngine engine, PluginManager plugins,
                             RestartManager restartManager) {
        this(config, engine, plugins, restartManager, "standard");
    }

    /**
     * 完整构造器：{@code redefinitionMode} 为 enhanced（JBR 增强模式）时启用慢重载提示。
     */
    public ReloadCoordinator(HotReloadConfig config, ClassRedefinitionEngine engine, PluginManager plugins,
                             RestartManager restartManager, String redefinitionMode) {
        this.debounceMillis = config.debounceMillis();
        this.engine = engine;
        this.plugins = plugins;
        this.restartManager = restartManager;
        this.staticFieldRefresher = new StaticFieldRefresher(engine.classRoots(), config.resetStatics());
        this.enumConstantRefresher = new EnumConstantRefresher(engine.classRoots());
        this.buildMarker = config.buildMarkerPath();
        this.stallTimeoutMs = config.stallTimeoutMs();
        this.perfLog = config.perfLog();
        this.slowPluginThresholdMs = config.slowPluginThresholdMs();
        this.redefinitionMode = (redefinitionMode == null || redefinitionMode.isBlank())
                ? "standard" : redefinitionMode;
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "hotreload-dispatcher");
            thread.setDaemon(true);
            return thread;
        };
        this.scheduler = Executors.newSingleThreadScheduledExecutor(factory);
        this.watchdogScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "hotreload-watchdog");
            thread.setDaemon(true);
            return thread;
        });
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
        if (pendingSinceMillis == 0L) {
            pendingSinceMillis = System.currentTimeMillis();
        }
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
        ReloadTimingTracker tracker = new ReloadTimingTracker(slowPluginThresholdMs);
        tracker.markFlushStart();
        tracker.debounceWaitMs(Math.max(0L, System.currentTimeMillis() - pendingSinceMillis));
        // 注入逐插件耗时回调，flush 结束在 finally 中清除，避免跨重载泄漏
        plugins.setPluginTimingSink(tracker::recordPlugin);
        ScheduledFuture<?> watchdog = scheduleStallWatchdog();
        try {
            Set<String> classes;
            Set<String> createdClassFiles;
            Set<String> deletedClassFiles;
            Set<Path> resources;
            boolean restartRequested = false;
            RedefinitionResult restartResult = null;
            List<String> pluginRestartReasons = List.of();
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
                pendingSinceMillis = 0L;
            }
            tracker.markCollectEnd();
            Set<String> redefinedNames = new LinkedHashSet<>();
            List<String> failed = new ArrayList<>();
            List<String> failureHints = new ArrayList<>();
            List<Outcome> outcomes = List.of();
            if (!classes.isEmpty()) {
                tracker.markEngineStart();
                RedefinitionResult result = engine.redefine(classes, tracker);
                tracker.markEngineEnd();
                tracker.markPluginStart();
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
                    RestartRequestBus.clear();
                    try {
                        plugins.fireClassesRedefined(new ClassesRedefinedEvent(result.redefined()));
                    } finally {
                        List<String> reasons = RestartRequestBus.drain();
                        if (!reasons.isEmpty()) {
                            pluginRestartReasons = reasons;
                            if (restartManager != null) {
                                restartRequested = true;
                            }
                        }
                        RestartRequestBus.clear();
                    }
                }
                // 失败且命中「必须重启」类提示时触发应用内快速重启（在 flush 收尾后统一调度，避免与资源事件竞态）
                if (restartManager != null && RestartManager.requiresRestart(result)) {
                    restartRequested = true;
                    restartResult = result;
                }
                tracker.markPluginEnd();
            }
            createdClassFiles.removeAll(redefinedNames);
            tracker.markPluginStart();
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
            tracker.markPluginEnd();
            // 先收口总耗时再写状态文件，避免 /status 的 timings.total 恒为 0
            tracker.markTotalEnd();
            if (!redefinedNames.isEmpty() || !resourceNames.isEmpty() || !failed.isEmpty()) {
                StatusReporter.report(new ArrayList<>(redefinedNames), resourceNames, failed, failureHints,
                        outcomes, tracker.snapshot());
            }
            // flush 结束：递增 generation 并更新概要，供 awaitReloadComplete 等待
            long generation = reloadGeneration.incrementAndGet();
            lastSummary = summarize(generation, outcomes, failed, restartRequested);
            if (restartManager != null) {
                if (restartResult != null) {
                    restartManager.onRestartRequired(restartResult);
                }
                if (!pluginRestartReasons.isEmpty()) {
                    restartManager.requestRestart(String.join("; ", pluginRestartReasons));
                }
            }
        } finally {
            // watchdog 与插件耗时回调必须取消/清除，保证正常完成或异常时不泄漏
            if (watchdog != null) {
                watchdog.cancel(false);
            }
            plugins.setPluginTimingSink(null);
            tracker.markTotalEnd();
            lastTimings = tracker.snapshot();
            logReloadSummary(lastTimings);
            noteSlowReloadHint(lastTimings);
        }
    }

    /**
     * 卡顿 watchdog：单次重载超过 {@code hotreload.stall-timeout-ms}（默认 15000ms）仍未结束时，
     * 输出一次全线程栈（截断格式）到日志，然后继续正常结束——不中断、不杀任何线程。
     * 0 表示关闭 watchdog。
     */
    private ScheduledFuture<?> scheduleStallWatchdog() {
        if (stallTimeoutMs <= 0L) {
            return null;
        }
        AtomicBoolean dumped = new AtomicBoolean();
        try {
            return watchdogScheduler.schedule(() -> {
                if (dumped.compareAndSet(false, true)) {
                    HotReloadLog.warn("reload exceeded stall threshold " + stallTimeoutMs
                            + "ms after flush start; dumping thread stacks (reload continues, nothing is killed)");
                    HotReloadLog.warn(StallWatchdog.captureThreadDump());
                }
            }, stallTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            HotReloadLog.debug("cannot schedule stall watchdog: " + e);
            return null;
        }
    }

    /**
     * 重载耗时摘要：默认 INFO 一行摘要；{@code hotreload.perf-log=true} 时追加逐阶段、
     * 逐插件明细。慢插件（超过 hotreload.slow-plugin-ms）单独 WARN。
     */
    private void logReloadSummary(ReloadTimings timings) {
        if (timings.totalMs() <= 0L && !perfLog) {
            return;
        }
        HotReloadLog.info("reload timings: " + timings.summary());
        if (perfLog) {
            HotReloadLog.info("reload timings detail: debounce=" + timings.debounceMs()
                    + "ms, collect=" + timings.collectMs()
                    + "ms, engine=" + timings.engineMs()
                    + "ms, safetyGate=" + timings.safetyGateMs()
                    + "ms, phaseA=" + timings.phaseAMs()
                    + "ms, phaseB=" + timings.phaseBMs()
                    + "ms, phaseC=" + timings.phaseCMs()
                    + "ms, pluginRefresh=" + timings.pluginRefreshMs()
                    + "ms, total=" + timings.totalMs() + "ms");
            for (Map.Entry<String, Long> entry : timings.pluginTimings().entrySet()) {
                HotReloadLog.info("plugin " + entry.getKey() + " refreshed in " + entry.getValue() + "ms");
            }
        }
        if (slowPluginThresholdMs > 0L) {
            for (Map.Entry<String, Long> entry : timings.pluginTimings().entrySet()) {
                if (entry.getValue() >= slowPluginThresholdMs) {
                    HotReloadLog.warn("slow plugin: " + entry.getKey() + " took " + entry.getValue()
                            + "ms (threshold " + slowPluginThresholdMs + "ms)");
                }
            }
        }
    }

    /**
     * 慢重载提示：JBR 增强模式下单次总耗时长（≥ {@value #SLOW_RELOAD_HINT_MS}ms）
     * 或最近 {@value #SLOW_RELOAD_TREND_ROUNDS} 轮连续变慢时，提示添加
     * {@code -XX:TieredStopAtLevel=1} 关闭分层编译以降低重定义开销。
     */
    private void noteSlowReloadHint(ReloadTimings timings) {
        recentTotalMs.addLast(timings.totalMs());
        while (recentTotalMs.size() > SLOW_RELOAD_TREND_ROUNDS + 1) {
            recentTotalMs.removeFirst();
        }
        if (slowReloadHintWanted(redefinitionMode, recentTotalMs, timings.totalMs())
                && shouldEmitSlowHint()
                && !tieredStopAtLevelOneActive()) {
            HotReloadLog.info("热重载耗时较长（total=" + timings.totalMs() + "ms）且当前为 JBR 增强模式："
                    + "可尝试添加 -XX:TieredStopAtLevel=1 关闭分层编译，"
                    + "降低类重定义与插桩开销；若仍慢可检查慢插件耗时（hotreload.perf-log=true）");
        }
    }

    /** 当前 JVM 是否已启用 -XX:TieredStopAtLevel=1（已启用时不再重复给出该建议）。 */
    private static boolean tieredStopAtLevelOneActive() {
        try {
            return JbrPrecheck.hasTieredStopAtLevelOne(ManagementFactory.getRuntimeMXBean().getInputArguments());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 慢重载提示判定：{@code mode} 非 enhanced 时恒为 false；否则单次总耗时长
     * （≥ {@value #SLOW_RELOAD_HINT_MS}ms）或最近 {@value #SLOW_RELOAD_TREND_ROUNDS} 轮连续变慢时返回 true。
     * 纯函数，供测试直接验证规则。
     */
    public static boolean slowReloadHintWanted(String mode, Deque<Long> recentTotals, long currentTotal) {
        if (!"enhanced".equals(mode)) {
            return false;
        }
        if (currentTotal >= SLOW_RELOAD_HINT_MS) {
            return true;
        }
        if (recentTotals == null || recentTotals.size() < SLOW_RELOAD_TREND_ROUNDS) {
            return false;
        }
        long[] rounds = recentTotals.stream().mapToLong(Long::longValue).toArray();
        int start = rounds.length - SLOW_RELOAD_TREND_ROUNDS;
        for (int i = start; i < rounds.length; i++) {
            if (rounds[i] < 1000L) {
                return false;
            }
        }
        for (int i = start + 1; i < rounds.length; i++) {
            if (rounds[i] < rounds[i - 1] * 1.2d) {
                return false;
            }
        }
        return true;
    }

    /** 慢重载提示节流：距上次提示超过 {@value #SLOW_RELOAD_HINT_INTERVAL_MS}ms 才再次输出。 */
    private boolean shouldEmitSlowHint() {
        long now = System.currentTimeMillis();
        if (now - lastSlowHintAtMillis < SLOW_RELOAD_HINT_INTERVAL_MS) {
            return false;
        }
        lastSlowHintAtMillis = now;
        return true;
    }

    /** 最近一次重载的分阶段耗时（供 /status 与测试读取；尚未发生重载时为全零）。 */
    public ReloadTimings lastTimings() {
        return lastTimings;
    }

    /**
     * 从一轮 outcome 列表统计概要：applied / skipped / rejected / failed 计数、首个 rejected 原因与是否触发快速重启。
     */
    private static FlushSummary summarize(long generation, List<Outcome> outcomes,
                                           List<String> failed, boolean restartRequested) {
        int applied = 0;
        int skipped = 0;
        int rejected = 0;
        String firstReason = "";
        if (outcomes != null) {
            for (Outcome outcome : outcomes) {
                if (outcome == null) {
                    continue;
                }
                String status = outcome.status();
                if (RedefinitionResult.OUTCOME_APPLIED.equals(status)) {
                    applied++;
                } else if (RedefinitionResult.OUTCOME_SKIPPED.equals(status)) {
                    skipped++;
                } else if (RedefinitionResult.OUTCOME_REJECTED.equals(status)) {
                    rejected++;
                    if (firstReason.isEmpty()) {
                        firstReason = sanitize(outcome.reason());
                    }
                }
            }
        }
        return new FlushSummary(generation, applied, skipped, rejected, safe(failed).size(),
                restartRequested, firstReason);
    }

    /**
     * 等待重载完成：{@code generation <= 0} 表示等待「下一次 flush」完成；否则等待 generation 达到指定值。
     * 超时或中断返回 {@code completed=false}。
     *
     * @param generation 目标 generation（<=0 表示下一次 flush）
     * @param timeoutMs  最长等待毫秒（<=0 表示仅查询当前状态不等待）
     * @return 等待结果，含目标是否达成、当前 generation 与最近一轮概要
     */
    public AwaitResult awaitReloadComplete(long generation, long timeoutMs) {
        long target = generation > 0 ? generation : reloadGeneration.get() + 1;
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (true) {
            long current = reloadGeneration.get();
            if (current >= target) {
                return new AwaitResult(true, current, lastSummary);
            }
            if (System.currentTimeMillis() >= deadline) {
                return new AwaitResult(false, current, lastSummary);
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new AwaitResult(false, reloadGeneration.get(), lastSummary);
            }
        }
    }

    /** 一轮 flush 的概要（供控制接口 / CLI / MCP 判定 apply_method）。 */
    public record FlushSummary(long generation, int applied, int skipped, int rejected,
                               int failed, boolean restartRequested, String reason) {
        /** 无 flush 发生过时的空概要。 */
        static final FlushSummary EMPTY = new FlushSummary(0L, 0, 0, 0, 0, false, "");
    }

    /** awaitReloadComplete 的返回：是否完成、当前 generation 与最近一轮概要。 */
    public record AwaitResult(boolean completed, long generation, FlushSummary summary) {
    }

    /** 最近一轮 flush 的 generation（0 表示尚未发生 flush），供控制接口 /status 暴露与 CLI 捕获基线。 */
    public long lastGeneration() {
        return lastSummary.generation();
    }

    /**
     * 最近一轮 flush 的概要（applied/skipped/rejected/failed、是否触发快速重启、首个 rejected 原因），
     * 供控制接口 /diagnose 暴露；尚未发生 flush 时为 {@link FlushSummary#EMPTY}。
     */
    public FlushSummary lastFlushSummary() {
        return lastSummary;
    }

    /**
     * 重定义引擎（供控制接口 /stale、/inspect 证据工具读取运行期类信息）。
     * 未配置引擎时返回 null。
     */
    public ClassRedefinitionEngine engine() {
        return engine;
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
        watchdogScheduler.shutdownNow();
    }

    private record MarkerStamp(FileTime modifiedTime, long size) {
        long modifiedMillis() {
            return modifiedTime.toMillis();
        }
    }
}
