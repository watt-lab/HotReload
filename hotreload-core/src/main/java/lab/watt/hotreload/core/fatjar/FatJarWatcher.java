package lab.watt.hotreload.core.fatjar;

import lab.watt.hotreload.core.HotReloadLog;
import lab.watt.hotreload.core.watch.FileChange;
import lab.watt.hotreload.core.watch.FileChangeKind;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 监听 Spring Boot fat-jar 所在目录：jar 被重新构建（debounce 合并、mtime/size 轮询兜底）后，
 * 重新解压 BOOT-INF/classes 并与上次快照 diff，把新增/修改/删除回放到解压目录并通知监听者。
 */
public final class FatJarWatcher implements AutoCloseable {

    private static final long POLL_INTERVAL_MILLIS = 100L;
    private static final int MAX_RELOAD_RETRIES = 5;

    private record JarStamp(long lastModifiedMillis, long size) {
    }

    private final Path fatJar;
    private final Path classesRoot;
    private final long debounceMillis;
    private final Consumer<FileChange> listener;
    private final Runnable libChangedListener;
    private final WatchService watchService;
    private final AtomicBoolean running = new AtomicBoolean();
    private final Object reloadLock = new Object();
    private Map<String, FatJarSupport.EntrySnapshot> snapshot;
    private Map<String, FatJarSupport.EntrySnapshot> libSnapshot;
    private JarStamp lastKnownStamp;
    private Thread thread;

    /**
     * @param fatJar          被监听的 fat-jar 文件
     * @param classesRoot     启动时解压出的 classes 根目录（后续变更也回放到这里）
     * @param initialSnapshot 启动解压时生成的条目快照
     * @param debounceMillis  jar 重建后的静默合并窗口
     * @param listener        变更回调（通常为 ReloadCoordinator::onFileChange）
     */
    public FatJarWatcher(Path fatJar,
                         Path classesRoot,
                         Map<String, FatJarSupport.EntrySnapshot> initialSnapshot,
                         long debounceMillis,
                         Consumer<FileChange> listener) throws IOException {
        this(fatJar, classesRoot, initialSnapshot, debounceMillis, listener, null);
    }

    /**
     * @param libChangedListener BOOT-INF/lib 依赖 jar 变化回调（通常触发 Fast Restart）；null 表示忽略
     */
    public FatJarWatcher(Path fatJar,
                         Path classesRoot,
                         Map<String, FatJarSupport.EntrySnapshot> initialSnapshot,
                         long debounceMillis,
                         Consumer<FileChange> listener,
                         Runnable libChangedListener) throws IOException {
        this.fatJar = Objects.requireNonNull(fatJar, "fatJar").toAbsolutePath().normalize();
        this.classesRoot = Objects.requireNonNull(classesRoot, "classesRoot").toAbsolutePath().normalize();
        Map<String, FatJarSupport.EntrySnapshot> initial = initialSnapshot == null ? Map.of() : initialSnapshot;
        this.snapshot = Collections.unmodifiableMap(new LinkedHashMap<>(initial));
        this.debounceMillis = Math.max(0L, debounceMillis);
        this.listener = Objects.requireNonNull(listener, "listener");
        this.libChangedListener = libChangedListener;
        this.watchService = FileSystems.getDefault().newWatchService();
        this.lastKnownStamp = currentStamp();
        Map<String, FatJarSupport.EntrySnapshot> initialLibs = Map.of();
        try {
            initialLibs = FatJarSupport.snapshotLibs(this.fatJar);
        } catch (IOException | RuntimeException e) {
            HotReloadLog.debug("cannot snapshot fat-jar BOOT-INF/lib entries for " + this.fatJar + ": " + e);
        }
        this.libSnapshot = Collections.unmodifiableMap(new LinkedHashMap<>(initialLibs));
    }

    /**
     * 启动后台 daemon 线程监听 fat-jar 更新；目录注册失败时退化为仅轮询 mtime/size。
     */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        registerJarDirectory();
        thread = new Thread(this::loop, "hotreload-fatjar-watcher");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * 解压目录根路径（供日志或测试读取）。
     */
    public Path classesRoot() {
        return classesRoot;
    }

    /**
     * 当前条目快照的只读副本。
     */
    public Map<String, FatJarSupport.EntrySnapshot> snapshot() {
        synchronized (reloadLock) {
            return snapshot;
        }
    }

    /**
     * 立即执行一次重解压 + diff + 回放（不等待 debounce）。包内可见，供测试确定性触发。
     *
     * @return jar 可正常读取并完成（或无需变更）返回 true；jar 暂不可读/损坏返回 false，下次重试
     */
    boolean reloadFromJar() {
        synchronized (reloadLock) {
            Path staging = null;
            Map<String, FatJarSupport.EntrySnapshot> current = null;
            Map<String, FatJarSupport.EntrySnapshot> currentMeta;
            Map<String, FatJarSupport.EntrySnapshot> currentLibs;
            try {
                currentMeta = FatJarSupport.snapshotClassesMeta(fatJar);
                currentLibs = FatJarSupport.snapshotLibs(fatJar);
                if (!snapshot.equals(currentMeta)) {
                    staging = Files.createTempDirectory("hotreload-fatjar-staging-");
                    current = FatJarSupport.extract(fatJar, staging);
                }
            } catch (IOException | RuntimeException e) {
                HotReloadLog.debug("skip fat-jar reload, cannot read " + fatJar + " yet: " + e);
                if (staging != null) {
                    FatJarSupport.deleteRecursively(staging);
                }
                return false;
            }
            try {
                Map<String, FatJarSupport.EntrySnapshot> previous = snapshot;
                int applied = 0;
                if (current != null) {
                    List<FileChange> changes = FatJarSupport.diff(previous, current, classesRoot);
                    Map<String, FatJarSupport.EntrySnapshot> updated = new LinkedHashMap<>(previous);
                    for (FileChange change : changes) {
                        String relative = relativePath(change.path());
                        if (relative == null) {
                            continue;
                        }
                        try {
                            applyChange(change, staging, relative);
                            if (change.kind() == FileChangeKind.DELETE) {
                                updated.remove(relative);
                            } else {
                                updated.put(relative, current.get(relative));
                            }
                            applied++;
                        } catch (IOException | RuntimeException e) {
                            // 单条目失败隔离：保留旧快照状态，下次重建时重新尝试
                            HotReloadLog.warn("failed to apply fat-jar change " + change.kind() + " " + change.path()
                                    + ": " + e);
                            continue;
                        }
                        notifyListener(change);
                    }
                    snapshot = Collections.unmodifiableMap(updated);
                }
                boolean libsChanged = !libSnapshot.equals(currentLibs);
                if (libsChanged) {
                    List<String> changedLibs = changedLibEntries(libSnapshot, currentLibs);
                    libSnapshot = Collections.unmodifiableMap(new LinkedHashMap<>(currentLibs));
                    HotReloadLog.info("fat-jar dependency lib(s) changed " + fatJar + ": " + changedLibs
                            + " (restart required)");
                }
                if (applied > 0) {
                    HotReloadLog.info("fat-jar updated " + fatJar + ": applied " + applied + " class/resource change(s)");
                } else if (!libsChanged) {
                    HotReloadLog.debug("fat-jar rebuilt without BOOT-INF/classes changes: " + fatJar);
                }
                if (libsChanged && libChangedListener != null) {
                    try {
                        libChangedListener.run();
                    } catch (Throwable t) {
                        HotReloadLog.warn("fat-jar lib changed listener failed: " + t, t);
                    }
                }
                return true;
            } finally {
                if (staging != null) {
                    FatJarSupport.deleteRecursively(staging);
                }
            }
        }
    }

    private static List<String> changedLibEntries(Map<String, FatJarSupport.EntrySnapshot> previous,
                                                  Map<String, FatJarSupport.EntrySnapshot> current) {
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, FatJarSupport.EntrySnapshot> entry : new java.util.TreeMap<>(current).entrySet()) {
            if (!entry.getValue().equals(previous.get(entry.getKey()))) {
                changed.add(entry.getKey());
            }
        }
        for (String oldName : new java.util.TreeSet<>(previous.keySet())) {
            if (!current.containsKey(oldName)) {
                changed.add(oldName + " (removed)");
            }
        }
        return changed;
    }

    private void registerJarDirectory() {
        Path parent = fatJar.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            HotReloadLog.warn("fat-jar parent directory not available, fallback to polling: " + fatJar);
            return;
        }
        try {
            parent.register(watchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE);
        } catch (IOException | RuntimeException e) {
            HotReloadLog.warn("cannot watch fat-jar directory " + parent + ", fallback to polling: " + e);
        }
    }

    private void loop() {
        boolean dirty = false;
        long lastEventAt = 0L;
        int failures = 0;
        while (running.get()) {
            WatchKey key;
            try {
                key = watchService.poll(POLL_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ClosedWatchServiceException e) {
                break;
            }
            long now = System.currentTimeMillis();
            boolean triggered = false;
            if (key != null) {
                try {
                    for (WatchEvent<?> event : key.pollEvents()) {
                        if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                            triggered = true;
                            continue;
                        }
                        Object context = event.context();
                        if (context instanceof Path name && name.getFileName().equals(fatJar.getFileName())) {
                            triggered = true;
                        }
                    }
                    key.reset();
                } catch (ClosedWatchServiceException e) {
                    break;
                }
            }
            JarStamp stamp = currentStamp();
            if (!Objects.equals(stamp, lastKnownStamp)) {
                lastKnownStamp = stamp;
                triggered = true;
            }
            if (triggered) {
                dirty = true;
                lastEventAt = now;
                failures = 0;
            }
            if (dirty && now - lastEventAt >= debounceMillis) {
                boolean ok;
                try {
                    HotReloadLog.info("detected fat-jar rebuild: " + fatJar);
                    ok = reloadFromJar();
                } catch (Throwable t) {
                    HotReloadLog.warn("unexpected fat-jar reload failure for " + fatJar + ": " + t, t);
                    ok = false;
                }
                dirty = false;
                if (!ok) {
                    if (failures < MAX_RELOAD_RETRIES) {
                        failures++;
                        dirty = true;
                        lastEventAt = System.currentTimeMillis();
                    } else if (failures == MAX_RELOAD_RETRIES) {
                        failures++;
                        HotReloadLog.warn("fat-jar reload failed repeatedly, waiting for next rebuild: " + fatJar);
                    }
                }
            }
        }
    }

    private JarStamp currentStamp() {
        try {
            BasicFileAttributes attrs = Files.readAttributes(fatJar, BasicFileAttributes.class);
            return new JarStamp(attrs.lastModifiedTime().toMillis(), attrs.size());
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private void applyChange(FileChange change, Path staging, String relative) throws IOException {
        if (change.kind() == FileChangeKind.DELETE) {
            Files.deleteIfExists(change.path());
            return;
        }
        Path stagingRoot = staging.toAbsolutePath().normalize();
        Path source = stagingRoot.resolve(relative).normalize();
        if (!source.startsWith(stagingRoot)) {
            throw new IOException("unsafe staged path: " + relative);
        }
        Path target = change.path();
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
    }

    private String relativePath(Path path) {
        try {
            return classesRoot.relativize(path).toString().replace('\\', '/');
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void notifyListener(FileChange change) {
        try {
            listener.accept(change);
        } catch (Throwable t) {
            HotReloadLog.warn("fat-jar change listener failed for " + change.path() + ": " + t, t);
        }
    }

    @Override
    public void close() {
        running.set(false);
        try {
            watchService.close();
        } catch (IOException ignored) {
            // ignore
        }
        Thread current = thread;
        if (current != null) {
            current.interrupt();
            if (current != Thread.currentThread()) {
                try {
                    current.join(1000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
