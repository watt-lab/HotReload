package lab.watt.hotreload.core.watch;

import lab.watt.hotreload.core.HotReloadLog;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 基于 JDK WatchService 的递归目录监听：监听根目录及其所有子目录，事件交由回调处理。
 * 同时维护文件快照（修改时间 + 大小），在事件队列 OVERFLOW 时通过全量扫描 diff 补发丢失事件。
 */
public final class DirectoryWatcher implements AutoCloseable {

    /**
     * 文件快照项：以修改时间与大小判断文件是否发生变化。
     */
    private record FileStamp(long lastModifiedMillis, long size) {
    }

    private final WatchService watchService;
    private final List<Path> roots;
    private final Map<WatchKey, Path> keyToDir = new ConcurrentHashMap<>();
    private final Map<Path, WatchKey> dirToKey = new ConcurrentHashMap<>();
    private final Object registrationLock = new Object();
    private final Map<Path, FileStamp> snapshot = new ConcurrentHashMap<>();
    private final Consumer<FileChange> listener;
    private final AtomicBoolean running = new AtomicBoolean();
    private Thread thread;

    public DirectoryWatcher(Collection<Path> roots, Consumer<FileChange> listener) throws IOException {
        this.roots = new ArrayList<>(roots);
        this.listener = listener;
        this.watchService = FileSystems.getDefault().newWatchService();
    }

    public void start() {
        Map<Path, FileStamp> initial = new LinkedHashMap<>();
        for (Path root : roots) {
            scanTree(root, true, initial);
        }
        replaceSnapshot(initial);
        thread = new Thread(this::loop, "hotreload-watcher");
        thread.setDaemon(true);
        running.set(true);
        thread.start();
    }

    /**
     * 仅建立初始文件快照（不注册监听、不启动线程），供测试直接构造基线。
     */
    void buildInitialSnapshot() {
        Map<Path, FileStamp> initial = new LinkedHashMap<>();
        for (Path root : roots) {
            scanTree(root, false, initial);
        }
        replaceSnapshot(initial);
    }

    /**
     * 递归扫描目录：按需注册监听并收集文件快照；单个文件/目录异常逐路径隔离，不影响其它路径。
     */
    private void scanTree(Path dir, boolean register, Map<Path, FileStamp> out) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        if (register) {
            // 全量扫描（start / OVERFLOW rescan）时强制刷新目录注册：同名目录被删除重建后旧 WatchKey 的
            // isValid() 在 reset 前仍为 true，仅靠 isValid 判断会复用失效注册导致后续事件丢失
            registerDirectory(dir, true);
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(dir)) {
            for (Path child : children) {
                try {
                    if (Files.isDirectory(child)) {
                        scanTree(child, register, out);
                    } else if (Files.isRegularFile(child)) {
                        FileStamp stamp = stampOf(child);
                        if (stamp != null) {
                            out.put(child, stamp);
                        }
                    }
                } catch (RuntimeException e) {
                    HotReloadLog.warn("cannot scan path " + child + ": " + e);
                }
            }
        } catch (IOException | RuntimeException e) {
            HotReloadLog.warn("cannot scan directory " + dir + ": " + e);
        }
    }

    private void registerDirectory(Path dir) {
        registerDirectory(dir, false);
    }

    /**
     * 注册目录监听；已有注册仍有效时复用，失效或 {@code replaceExisting} 时取消旧监听并重新注册。
     *
     * @param replaceExisting 目录被重建/新出现时传 true：取消同名路径残留的旧 WatchKey 并强制重新注册
     */
    private void registerDirectory(Path dir, boolean replaceExisting) {
        synchronized (registrationLock) {
            WatchKey existing = dirToKey.get(dir);
            if (existing != null) {
                if (!replaceExisting && existing.isValid()) {
                    return;
                }
                dirToKey.remove(dir);
                keyToDir.remove(existing);
                // 必须先取消旧 key 再注册新 key：Windows WatchService 对同一目录共享底层注册，
                // 先注册后取消会把新注册一起废掉导致后续事件丢失
                existing.cancel();
            }
            try {
                WatchKey key = dir.register(watchService,
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        StandardWatchEventKinds.ENTRY_DELETE);
                dirToKey.put(dir, key);
                keyToDir.put(key, dir);
            } catch (IOException | RuntimeException e) {
                HotReloadLog.warn("cannot watch directory " + dir + ": " + e);
            }
        }
    }

    /**
     * 清理单个 WatchKey 对应的注册映射；仅当目录当前仍映射到该 Key 时才移除，避免误删新注册。
     */
    private void unregisterKey(WatchKey key) {
        Path dir = keyToDir.remove(key);
        if (dir != null) {
            dirToKey.remove(dir, key);
        }
    }

    /**
     * 取消目录及其子目录的全部监听注册（目录被删除时调用），保证同名重建时可重新注册。
     */
    private void unregisterDirectoryTree(Path dir) {
        List<WatchKey> staleKeys = new ArrayList<>();
        synchronized (registrationLock) {
            if (!dirToKey.containsKey(dir)) {
                return;
            }
            List<Path> matched = new ArrayList<>();
            for (Path watched : dirToKey.keySet()) {
                if (watched.equals(dir) || watched.startsWith(dir)) {
                    matched.add(watched);
                }
            }
            for (Path watched : matched) {
                WatchKey key = dirToKey.remove(watched);
                if (key != null) {
                    keyToDir.remove(key);
                    staleKeys.add(key);
                }
            }
        }
        for (WatchKey key : staleKeys) {
            key.cancel();
        }
    }

    private void registerRecursively(Path dir) {
        registerRecursively(dir, true);
    }

    private void registerRecursively(Path dir, boolean replaceExisting) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        registerDirectory(dir, replaceExisting);
        try (DirectoryStream<Path> children = Files.newDirectoryStream(dir)) {
            for (Path child : children) {
                try {
                    if (Files.isDirectory(child)) {
                        registerRecursively(child, replaceExisting);
                    }
                } catch (RuntimeException e) {
                    HotReloadLog.warn("cannot scan directory " + child + ": " + e);
                }
            }
        } catch (IOException | RuntimeException e) {
            HotReloadLog.warn("cannot scan directory " + dir + ": " + e);
        }
    }

    /**
     * 扫描重建目录中的文件，对快照中不存在的文件补发 CREATE 事件并更新快照。
     * 用于目录删除后立即重建的场景：重建前创建的文件事件可能已丢失（旧 WatchKey 失效）。
     */
    private void emitCreatesForNewDirectory(Path dir) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(dir)) {
            for (Path child : children) {
                try {
                    if (Files.isRegularFile(child)) {
                        if (!snapshot.containsKey(child)) {
                            FileStamp stamp = stampOf(child);
                            if (stamp != null) {
                                snapshot.put(child, stamp);
                                FileChange change = new FileChange(child, rootOf(dir), FileChangeKind.CREATE);
                                try {
                                    listener.accept(change);
                                } catch (Throwable t) {
                                    HotReloadLog.warn("file change listener failed for " + child + ": " + t, t);
                                }
                            }
                        }
                    } else if (Files.isDirectory(child)) {
                        emitCreatesForNewDirectory(child);
                    }
                } catch (RuntimeException e) {
                    HotReloadLog.warn("cannot scan path " + child + ": " + e);
                }
            }
        } catch (IOException | RuntimeException e) {
            HotReloadLog.warn("cannot scan directory " + dir + ": " + e);
        }
    }

    private FileStamp stampOf(Path file) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            if (!attrs.isRegularFile()) {
                return null;
            }
            return new FileStamp(attrs.lastModifiedTime().toMillis(), attrs.size());
        } catch (IOException | RuntimeException e) {
            HotReloadLog.warn("cannot read file attributes " + file + ": " + e);
            return null;
        }
    }

    private void replaceSnapshot(Map<Path, FileStamp> current) {
        snapshot.clear();
        snapshot.putAll(current);
    }

    private void loop() {
        while (running.get()) {
            WatchKey key;
            try {
                key = watchService.poll(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ClosedWatchServiceException e) {
                // watcher 已关闭（JVM 退出或 close 被调用），安静退出
                break;
            }
            if (key == null) {
                continue;
            }
            Path dir = keyToDir.get(key);
            if (dir == null) {
                key.cancel();
                continue;
            }
            for (WatchEvent<?> event : key.pollEvents()) {
                WatchEvent.Kind<?> kind = event.kind();
                if (kind == StandardWatchEventKinds.OVERFLOW) {
                    HotReloadLog.warn("file watch overflow in " + dir + ", rescanning watched roots");
                    try {
                        rescanAfterOverflow();
                    } catch (RuntimeException e) {
                        HotReloadLog.warn("overflow rescan failed: " + e, e);
                    }
                    continue;
                }
                Object context = event.context();
                if (!(context instanceof Path name)) {
                    continue;
                }
                Path child = dir.resolve(name);
                if (kind == StandardWatchEventKinds.ENTRY_CREATE && Files.isDirectory(child)) {
                    // 新建或同名重建目录：取消同名旧注册并递归注册，保证后续文件事件不丢失
                    registerRecursively(child);
                    // 重建前可能已有文件创建（旧 WatchKey 已失效，CREATE 事件丢失），扫描补发
                    emitCreatesForNewDirectory(child);
                    continue;
                }
                if (kind == StandardWatchEventKinds.ENTRY_DELETE) {
                    // 被监听的子目录被删除：若目录已同名重建（仍存在），不注销——旧 WatchKey 仍可投递
                    // 重建前已创建文件的 CREATE 事件；ENTRY_CREATE 分支会重新注册并补发遗漏事件
                    if (!Files.exists(child)) {
                        unregisterDirectoryTree(child);
                    }
                }
                FileChangeKind changeKind = kind == StandardWatchEventKinds.ENTRY_CREATE
                        ? FileChangeKind.CREATE
                        : kind == StandardWatchEventKinds.ENTRY_DELETE ? FileChangeKind.DELETE : FileChangeKind.MODIFY;
                handleFileEvent(dir, child, changeKind);
            }
            try {
                if (!key.reset()) {
                    unregisterKey(key);
                }
            } catch (ClosedWatchServiceException e) {
                break;
            }
        }
    }

    /**
     * 处理单个正常文件事件：同步更新快照后通知监听者。包内可见，供测试直接触发正常事件路径。
     */
    void handleFileEvent(Path dir, Path child, FileChangeKind changeKind) {
        updateSnapshotOnEvent(child, changeKind);
        try {
            listener.accept(new FileChange(child, rootOf(dir), changeKind));
        } catch (Throwable t) {
            HotReloadLog.warn("file change listener failed for " + child + ": " + t, t);
        }
    }

    private void updateSnapshotOnEvent(Path child, FileChangeKind changeKind) {
        if (changeKind == FileChangeKind.DELETE) {
            snapshot.remove(child);
            return;
        }
        FileStamp stamp = stampOf(child);
        if (stamp != null) {
            snapshot.put(child, stamp);
        } else {
            // 文件在事件处理时已不存在（或被删除），保持快照与磁盘一致
            snapshot.remove(child);
        }
    }

    /**
     * 立即对全部监听根目录做一次全量 rescan（供控制接口 / 手动触发使用），
     * 与 OVERFLOW 恢复共享同一套 diff 逻辑；与监听线程的 rescan 互斥，保证并发触发线程安全。
     */
    public synchronized void rescanNow() {
        rescanAfterOverflow();
    }

    /**
     * OVERFLOW 后的全量恢复：重新扫描全部根目录并与快照 diff，补发丢失的 CREATE/MODIFY/DELETE 事件；
     * 扫描过程中发现的新子目录会递归注册监听，补发后更新快照避免重复补发。包内可见，供测试确定性调用。
     */
    synchronized void rescanAfterOverflow() {
        Map<Path, FileStamp> current = new LinkedHashMap<>();
        for (Path root : roots) {
            scanTree(root, true, current);
        }
        List<FileChange> changes = new ArrayList<>();
        List<Path> currentPaths = new ArrayList<>(current.keySet());
        currentPaths.sort(Comparator.naturalOrder());
        for (Path path : currentPaths) {
            FileStamp now = current.get(path);
            FileStamp old = snapshot.get(path);
            Path root = rootOf(path.getParent());
            if (old == null) {
                changes.add(new FileChange(path, root, FileChangeKind.CREATE));
            } else if (!old.equals(now)) {
                changes.add(new FileChange(path, root, FileChangeKind.MODIFY));
            }
        }
        List<Path> removed = new ArrayList<>();
        for (Path path : snapshot.keySet()) {
            if (!current.containsKey(path)) {
                removed.add(path);
            }
        }
        removed.sort(Comparator.naturalOrder());
        for (Path path : removed) {
            changes.add(new FileChange(path, rootOf(path.getParent()), FileChangeKind.DELETE));
        }
        try {
            for (FileChange change : changes) {
                try {
                    listener.accept(change);
                } catch (Throwable t) {
                    HotReloadLog.warn("file change listener failed for " + change.path() + ": " + t, t);
                }
            }
        } finally {
            replaceSnapshot(current);
        }
    }

    /**
     * 当前已注册监听的目录集合（包内可见，供测试断言新子目录已被注册）。
     */
    Set<Path> watchedDirectories() {
        return Set.copyOf(dirToKey.keySet());
    }

    private Path rootOf(Path dir) {
        Path best = dir;
        for (Path root : roots) {
            if (dir.startsWith(root) && (best == dir || root.getNameCount() > best.getNameCount())) {
                best = root;
            }
        }
        return best;
    }

    @Override
    public void close() {
        running.set(false);
        try {
            watchService.close();
        } catch (IOException ignored) {
            // ignore
        }
        if (thread != null) {
            thread.interrupt();
        }
    }
}
