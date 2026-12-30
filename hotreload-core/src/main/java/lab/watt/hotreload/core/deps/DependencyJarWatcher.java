package lab.watt.hotreload.core.deps;

import lab.watt.hotreload.core.HotReloadLog;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 监听「依赖投递目录」（deps dir）：目录中新出现/更新的 {@code .jar} 与清单文件
 * {@code hotreload-deps.txt}（每行一个 jar 绝对路径，# 开头注释与空行忽略）在去抖后由
 * {@link DependencyJarAppender} 追加到 system class loader 搜索路径；供 IDEA 插件 / MCP / 构建工具
 * 把新增依赖 jar 放入该目录或写入清单即可生效。
 *
 * <p>行为约定：
 * <ul>
 *   <li>{@link #start()} 时先注册 WatchService 再扫描目录中已有的 jar、以及清单文件中列出的已存在 jar 并尝试追加
 *       （避免注册与扫描之间放入的 jar 漏掉，已追加的由 appender 按规范化路径去重）；</li>
 *   <li>后台 daemon 线程 {@code hotreload-deps-watcher} 监听 {@code ENTRY_CREATE}/{@code ENTRY_MODIFY}，
 *       响应文件名以 {@code .jar}（大小写不敏感）结尾或等于 {@code hotreload-deps.txt} 的事件；
 *       去抖窗口内的多次事件合并为一次全目录 + 清单扫描；</li>
 *   <li>清单文件缺失、空行/注释、坏行（非绝对路径、非 jar、非法路径）以及清单中不存在的 jar 按 debug 日志忽略，
 *       不影响目录内 jar 的监听与追加；</li>
 *   <li>发生 {@code OVERFLOW} 时立即全量重扫目录兜底；半成品/损坏 jar 打开失败后在去抖窗口内自动重试（最多 5 次），
 *       之后等待下一次文件事件；</li>
 *   <li>{@code depsDir} 在 {@link #start()} 时不存在则告警并跳过（不创建目录、不启动线程），之后创建也不会被监听；</li>
 *   <li>逐个事件/单次扫描的异常隔离，不影响监听线程继续运行；{@link #close()} 关闭 WatchService 并停止线程，
 *       可重复调用，且不要求 {@code start()} 已调用。</li>
 * </ul>
 *
 * <p>限制：只对 system class loader 生效（Spring Boot fat-jar 的 LaunchedClassLoader 不支持，会被 appender
 * 记入 unsupported）；只监听目录第一层的 jar，不递归子目录；清单中的 jar 可以位于任意目录（相对路径行忽略）；
 * 同一路径的 jar 被覆盖更新不会重复追加。
 */
public final class DependencyJarWatcher implements AutoCloseable {

    private static final String THREAD_NAME = "hotreload-deps-watcher";
    private static final long POLL_INTERVAL_MILLIS = 100L;
    private static final int MAX_SCAN_RETRIES = 5;

    private final Instrumentation instrumentation;
    private final Path depsDir;
    private final long debounceMillis;
    private final Consumer<DependencyJarAppender.AppendResult> listener;
    private final DependencyJarAppender appender = new DependencyJarAppender();
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile WatchService watchService;
    private volatile Thread thread;

    /**
     * @param instrumentation agent 拿到的 Instrumentation（可为 null，此时追加被 appender 安全忽略）
     * @param depsDir         依赖投递目录
     * @param debounceMillis  文件事件去抖窗口（毫秒，负数按 0 处理）
     */
    public DependencyJarWatcher(Instrumentation instrumentation, Path depsDir, long debounceMillis) {
        this(instrumentation, depsDir, debounceMillis, null);
    }

    /**
     * @param instrumentation agent 拿到的 Instrumentation（可为 null，此时追加被 appender 安全忽略）
     * @param depsDir         依赖投递目录
     * @param debounceMillis  文件事件去抖窗口（毫秒，负数按 0 处理）
     * @param listener        每次扫描追加后的结果回调（可为 null；回调异常被隔离，不影响监听线程）
     */
    public DependencyJarWatcher(Instrumentation instrumentation,
                                Path depsDir,
                                long debounceMillis,
                                Consumer<DependencyJarAppender.AppendResult> listener) {
        this.instrumentation = instrumentation;
        this.depsDir = Objects.requireNonNull(depsDir, "depsDir").toAbsolutePath().normalize();
        this.debounceMillis = Math.max(0L, debounceMillis);
        this.listener = listener;
    }

    /**
     * 启动依赖监听：目录不存在或监听注册失败时告警并安全返回（不启动线程）；重复调用无效果。
     */
    public synchronized void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        if (!Files.isDirectory(depsDir)) {
            HotReloadLog.warn("dependency directory not found, dependency jar watching skipped: " + depsDir);
            running.set(false);
            return;
        }
        WatchService service;
        try {
            service = FileSystems.getDefault().newWatchService();
        } catch (IOException | RuntimeException e) {
            HotReloadLog.warn("cannot create watch service for dependency directory " + depsDir + ": " + e, e);
            running.set(false);
            return;
        }
        try {
            depsDir.register(service, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY);
        } catch (IOException | RuntimeException e) {
            closeQuietly(service);
            HotReloadLog.warn("cannot watch dependency directory " + depsDir
                    + ", dependency jar watching skipped: " + e, e);
            running.set(false);
            return;
        }
        watchService = service;
        // 先注册监听再扫描已有 jar，避免两步之间放入的 jar 漏掉（已追加的由 appender 去重）
        DependencyJarAppender.AppendResult scanned = null;
        try {
            scanned = scanAndAppend();
        } catch (Throwable t) {
            HotReloadLog.warn("initial dependency jar scan failed for " + depsDir + ": " + t, t);
        }
        DependencyJarAppender.AppendResult initial = scanned;
        Thread worker = new Thread(() -> loop(service, initial), THREAD_NAME);
        worker.setDaemon(true);
        thread = worker;
        worker.start();
    }

    /**
     * 被监听的依赖投递目录（规范化绝对路径）。
     */
    public Path depsDir() {
        return depsDir;
    }

    /**
     * 立即扫描 deps 目录下全部 jar 与清单文件 {@code hotreload-deps.txt} 中列出的已存在 jar，
     * 并尝试追加一次（已追加的由 appender 去重），同时触发 listener 回调。
     */
    DependencyJarAppender.AppendResult scanAndAppend() {
        List<Path> jars = new ArrayList<>(listJarFiles());
        jars.addAll(listManifestJars());
        DependencyJarAppender.AppendResult result = appender.append(instrumentation, jars);
        notifyListener(result);
        return result;
    }

    /**
     * 内部使用的 appender（供测试读取已追加集合）。
     */
    DependencyJarAppender appender() {
        return appender;
    }

    /**
     * 后台监听线程（未启动或启动失败时为 null），供测试断言线程命名与退出。
     */
    Thread workerThread() {
        return thread;
    }

    private List<Path> listJarFiles() {
        List<Path> jars = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(depsDir)) {
            for (Path child : stream) {
                try {
                    if (Files.isRegularFile(child) && DependencyJarAppender.isJarFileName(child.getFileName())) {
                        jars.add(child);
                    }
                } catch (RuntimeException e) {
                    HotReloadLog.warn("cannot inspect dependency path " + child + ": " + e);
                }
            }
        } catch (IOException | RuntimeException e) {
            HotReloadLog.warn("cannot list dependency directory " + depsDir + ": " + e);
        }
        jars.sort(Comparator.naturalOrder());
        return jars;
    }

    /**
     * 解析 deps 目录下的依赖清单文件，只返回磁盘上真实存在且文件名以 {@code .jar} 结尾的路径。
     * 清单缺失或坏行由 {@link DependencyManifest} 以 debug 日志忽略，不影响目录内 jar 监听。
     */
    private List<Path> listManifestJars() {
        Path manifest = depsDir.resolve(DependencyManifest.FILE_NAME);
        List<Path> entries = DependencyManifest.read(manifest);
        if (entries.isEmpty()) {
            return List.of();
        }
        List<Path> jars = new ArrayList<>();
        for (Path entry : entries) {
            try {
                if (Files.isRegularFile(entry) && DependencyJarAppender.isJarFileName(entry.getFileName())) {
                    jars.add(entry);
                } else {
                    HotReloadLog.debug("skip missing/non-jar dependency manifest entry: " + entry);
                }
            } catch (RuntimeException e) {
                HotReloadLog.debug("cannot inspect dependency manifest entry " + entry + ": " + e);
            }
        }
        return jars;
    }

    private static boolean isWatchedEntry(Path name) {
        if (name == null) {
            return false;
        }
        return DependencyJarAppender.isJarFileName(name) || DependencyManifest.isManifestFileName(name);
    }

    private void loop(WatchService service, DependencyJarAppender.AppendResult initial) {
        boolean dirty = initial != null && initial.hasRetryableFailures();
        long lastEventAt = System.currentTimeMillis();
        int retries = dirty ? 1 : 0;
        while (running.get()) {
            WatchKey key;
            try {
                key = service.poll(POLL_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ClosedWatchServiceException e) {
                break;
            }
            long now = System.currentTimeMillis();
            if (key != null) {
                try {
                    for (WatchEvent<?> event : key.pollEvents()) {
                        try {
                            WatchEvent.Kind<?> kind = event.kind();
                            if (kind == StandardWatchEventKinds.OVERFLOW) {
                                HotReloadLog.warn("dependency jar watch overflow in " + depsDir + ", rescanning");
                                dirty = false;
                                retries = 0;
                                try {
                                    DependencyJarAppender.AppendResult result = scanAndAppend();
                                    if (result.hasRetryableFailures()) {
                                        retries = 1;
                                        dirty = true;
                                        lastEventAt = System.currentTimeMillis();
                                    }
                                } catch (Throwable t) {
                                    HotReloadLog.warn("dependency jar rescan after overflow failed for "
                                            + depsDir + ": " + t, t);
                                }
                                continue;
                            }
                            Object context = event.context();
                            if (context instanceof Path name && isWatchedEntry(name)) {
                                dirty = true;
                                lastEventAt = now;
                                retries = 0;
                            }
                        } catch (RuntimeException e) {
                            HotReloadLog.warn("failed to handle dependency watch event in " + depsDir + ": " + e, e);
                        }
                    }
                } catch (ClosedWatchServiceException e) {
                    break;
                } catch (RuntimeException e) {
                    HotReloadLog.warn("failed to poll dependency watch events in " + depsDir + ": " + e, e);
                }
                try {
                    if (!key.reset()) {
                        HotReloadLog.warn("dependency directory is no longer watchable, stop watching: " + depsDir);
                        break;
                    }
                } catch (ClosedWatchServiceException e) {
                    break;
                }
            }
            if (dirty && now - lastEventAt >= debounceMillis) {
                DependencyJarAppender.AppendResult result = null;
                try {
                    result = scanAndAppend();
                } catch (Throwable t) {
                    HotReloadLog.warn("dependency jar scan failed for " + depsDir + ": " + t, t);
                }
                dirty = false;
                if (result != null && result.hasRetryableFailures() && retries < MAX_SCAN_RETRIES) {
                    retries++;
                    dirty = true;
                    lastEventAt = System.currentTimeMillis();
                } else {
                    retries = 0;
                }
            }
        }
    }

    private void notifyListener(DependencyJarAppender.AppendResult result) {
        if (listener == null) {
            return;
        }
        try {
            listener.accept(result);
        } catch (Throwable t) {
            HotReloadLog.warn("dependency jar listener failed: " + t, t);
        }
    }

    /**
     * 关闭监听：停止后台线程并关闭 WatchService；可重复调用。
     */
    @Override
    public void close() {
        running.set(false);
        WatchService service = watchService;
        if (service != null) {
            closeQuietly(service);
        }
        Thread worker = thread;
        if (worker != null) {
            worker.interrupt();
            if (worker != Thread.currentThread()) {
                try {
                    worker.join(1000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static void closeQuietly(WatchService service) {
        try {
            service.close();
        } catch (IOException ignored) {
            // ignore
        }
    }
}
