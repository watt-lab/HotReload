package lab.watt.hotreload.core.watch;

import lab.watt.hotreload.core.HotReloadLog;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 基于 JDK WatchService 的递归目录监听：监听根目录及其所有子目录，事件交由回调处理。
 */
public final class DirectoryWatcher implements AutoCloseable {

    private final WatchService watchService;
    private final List<Path> roots;
    private final Map<WatchKey, Path> keyToDir = new ConcurrentHashMap<>();
    private final Consumer<FileChange> listener;
    private final AtomicBoolean running = new AtomicBoolean();
    private Thread thread;

    public DirectoryWatcher(Collection<Path> roots, Consumer<FileChange> listener) throws IOException {
        this.roots = new ArrayList<>(roots);
        this.listener = listener;
        this.watchService = FileSystems.getDefault().newWatchService();
    }

    public void start() {
        for (Path root : roots) {
            registerRecursively(root);
        }
        thread = new Thread(this::loop, "hotreload-watcher");
        thread.setDaemon(true);
        running.set(true);
        thread.start();
    }

    private void registerRecursively(Path dir) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try {
            WatchKey key = dir.register(watchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE);
            keyToDir.put(key, dir);
        } catch (IOException e) {
            HotReloadLog.warn("cannot watch directory " + dir + ": " + e);
            return;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(dir)) {
            for (Path child : children) {
                if (Files.isDirectory(child)) {
                    registerRecursively(child);
                }
            }
        } catch (IOException e) {
            HotReloadLog.warn("cannot scan directory " + dir + ": " + e);
        }
    }

    private void loop() {
        while (running.get()) {
            WatchKey key;
            try {
                key = watchService.poll(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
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
                    HotReloadLog.warn("file watch overflow in " + dir + ", some events may have been lost");
                    continue;
                }
                Object context = event.context();
                if (!(context instanceof Path name)) {
                    continue;
                }
                Path child = dir.resolve(name);
                if (kind == StandardWatchEventKinds.ENTRY_CREATE && Files.isDirectory(child)) {
                    registerRecursively(child);
                    continue;
                }
                FileChangeKind changeKind = kind == StandardWatchEventKinds.ENTRY_CREATE
                        ? FileChangeKind.CREATE
                        : kind == StandardWatchEventKinds.ENTRY_DELETE ? FileChangeKind.DELETE : FileChangeKind.MODIFY;
                try {
                    listener.accept(new FileChange(child, rootOf(dir), changeKind));
                } catch (Throwable t) {
                    HotReloadLog.warn("file change listener failed for " + child + ": " + t, t);
                }
            }
            if (!key.reset()) {
                keyToDir.remove(key);
            }
        }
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
