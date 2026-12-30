package lab.watt.hotreload.core.watch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 被监听子目录「删除 → 同名重建 → 再新建文件」后的监听恢复测试：
 * 旧 {@code WatchKey} 失效时清理 {@code keyToDir}/{@code watchedDirs}，重建目录的 CREATE 事件与
 * OVERFLOW rescan 都必须重新注册监听，后续文件事件不丢失。
 */
class DirectoryWatcherRecreateTest {

    private static final long AWAIT_TIMEOUT_MILLIS = 5_000L;

    @TempDir
    Path tempDir;

    private final List<FileChange> events = Collections.synchronizedList(new ArrayList<>());

    @Test
    void deletedAndRecreatedSubdirectoryIsRewatchedAndReceivesNewFileEvents() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Path sub = Files.createDirectories(root.resolve("pkg"));

        try (DirectoryWatcher watcher = new DirectoryWatcher(List.of(root), events::add)) {
            watcher.start();
            assertTrue(await(() -> watcher.watchedDirectories().contains(root)
                            && watcher.watchedDirectories().contains(sub)),
                    "启动后应注册根目录与子目录: " + watcher.watchedDirectories());

            Path baseline = Files.writeString(sub.resolve("Baseline.class"), "v1");
            assertTrue(await(() -> hasEvent(baseline, FileChangeKind.CREATE)),
                    "基线文件 CREATE 事件应到达: " + snapshotEvents());

            deleteRecursively(sub);
            assertTrue(await(() -> !watcher.watchedDirectories().contains(sub)),
                    "被删除目录的监听应在旧 WatchKey 失效后清理: " + watcher.watchedDirectories());

            Files.createDirectories(sub);
            assertTrue(await(() -> watcher.watchedDirectories().contains(sub)),
                    "同名重建目录应被重新注册监听: " + watcher.watchedDirectories());

            Path second = Files.writeString(sub.resolve("Second.class"), "v2");
            assertTrue(await(() -> hasEvent(second, FileChangeKind.CREATE)),
                    "重建目录后的新文件 CREATE 事件应到达: " + snapshotEvents());
        }
    }

    @Test
    void immediatelyRecreatedSubdirectoryIsRewatchedWithoutMissingEvents() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Path sub = Files.createDirectories(root.resolve("pkg"));

        try (DirectoryWatcher watcher = new DirectoryWatcher(List.of(root), events::add)) {
            watcher.start();
            assertTrue(await(() -> watcher.watchedDirectories().contains(sub)),
                    "启动后应注册子目录: " + watcher.watchedDirectories());

            // 删除后立即同名重建并写入新文件：旧 WatchKey 可能尚未清理，CREATE 分支必须能重新注册
            deleteRecursively(sub);
            Files.createDirectories(sub);
            Path fresh = Files.writeString(sub.resolve("Fresh.class"), "fresh");
            assertTrue(await(() -> hasEvent(fresh, FileChangeKind.CREATE)),
                    "删除后立即重建的目录中新建文件应收到 CREATE: " + snapshotEvents());
            assertTrue(await(() -> watcher.watchedDirectories().contains(sub)),
                    "立即重建的目录应保持已注册监听: " + watcher.watchedDirectories());
        }
    }

    @Test
    void rescanAfterRecreateReplacesStaleRegistrationInsteadOfBeingBlockedByWatchedDirs() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Path sub = Files.createDirectories(root.resolve("pkg"));

        try (DirectoryWatcher watcher = new DirectoryWatcher(List.of(root), events::add)) {
            // 不启动监听线程，模拟 OVERFLOW rescan 建立过注册后目录被删除重建
            watcher.buildInitialSnapshot();
            watcher.rescanAfterOverflow();
            assertTrue(watcher.watchedDirectories().contains(root)
                            && watcher.watchedDirectories().contains(sub),
                    "首次 rescan 应注册根目录与子目录: " + watcher.watchedDirectories());

            deleteRecursively(sub);
            Files.createDirectories(sub);

            // 旧 WatchKey 仍指向已删除目录：rescan 不得被 watchedDirs 去重挡住
            watcher.rescanAfterOverflow();
            watcher.start();
            assertTrue(await(() -> watcher.watchedDirectories().contains(sub)),
                    "rescan 后重建目录应重新注册: " + watcher.watchedDirectories());

            Path created = Files.writeString(sub.resolve("AfterRescan.class"), "after");
            assertTrue(await(() -> hasEvent(created, FileChangeKind.CREATE)),
                    "rescan 恢复后的目录中新建文件应收到 CREATE: " + snapshotEvents());
        }
    }

    private boolean hasEvent(Path path, FileChangeKind kind) {
        for (FileChange change : snapshotEvents()) {
            if (change.path().equals(path) && change.kind() == kind) {
                return true;
            }
        }
        return false;
    }

    private List<FileChange> snapshotEvents() {
        synchronized (events) {
            return new ArrayList<>(events);
        }
    }

    private static boolean await(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20L);
        }
        return condition.getAsBoolean();
    }

    private static boolean await(BooleanSupplier condition) throws InterruptedException {
        return await(condition, AWAIT_TIMEOUT_MILLIS);
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(dir)) {
            for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
