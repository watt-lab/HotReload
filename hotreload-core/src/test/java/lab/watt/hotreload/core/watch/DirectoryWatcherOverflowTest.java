package lab.watt.hotreload.core.watch;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DirectoryWatcher OVERFLOW 全量 rescan 恢复测试：通过包内入口确定性触发溢出处理与正常事件路径。
 */
class DirectoryWatcherOverflowTest {

    @TempDir
    Path tempDir;

    private final List<FileChange> events = Collections.synchronizedList(new ArrayList<>());

    private DirectoryWatcher newWatcher(Path... roots) throws IOException {
        return new DirectoryWatcher(List.of(roots), events::add);
    }

    @Test
    void rescanEmitsCreateModifyDeleteAndSkipsUnchanged() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Files.writeString(root.resolve("Unchanged.class"), "same");
        Path modified = Files.writeString(root.resolve("Modified.class"), "old");
        Files.writeString(root.resolve("Deleted.class"), "bye");
        Path pkg = Files.createDirectories(root.resolve("pkg"));
        Path nestedModified = Files.writeString(pkg.resolve("Nested.class"), "v1");

        try (DirectoryWatcher watcher = newWatcher(root)) {
            watcher.buildInitialSnapshot();

            Files.writeString(modified, "old-content-lengthened");
            Files.writeString(nestedModified, "v2222");
            Files.delete(root.resolve("Deleted.class"));
            Path added = Files.writeString(root.resolve("Added.class"), "new");
            Path addedNested = Files.writeString(pkg.resolve("AddedNested.class"), "new-nested");

            watcher.rescanAfterOverflow();

            Map<Path, FileChange> byPath = byPath(events);
            assertEquals(5, events.size(), "仅应补发 4 个变化文件对应的新增/修改/删除事件: " + events);
            assertChange(byPath, added, root, FileChangeKind.CREATE);
            assertChange(byPath, addedNested, root, FileChangeKind.CREATE);
            assertChange(byPath, modified, root, FileChangeKind.MODIFY);
            assertChange(byPath, nestedModified, root, FileChangeKind.MODIFY);
            assertChange(byPath, root.resolve("Deleted.class"), root, FileChangeKind.DELETE);
            assertFalse(byPath.containsKey(root.resolve("Unchanged.class")), "未变化文件不应产生事件");
        }
    }

    @Test
    void rescanDetectsMtimeOnlyChange() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Path file = Files.writeString(root.resolve("MtimeOnly.class"), "data");

        try (DirectoryWatcher watcher = newWatcher(root)) {
            watcher.buildInitialSnapshot();

            long bumped = Files.getLastModifiedTime(file).toMillis() + 10_000L;
            Files.setLastModifiedTime(file, FileTime.fromMillis(bumped));

            watcher.rescanAfterOverflow();

            assertEquals(1, events.size(), "mtime 变化应补发一次 MODIFY: " + events);
            assertChange(byPath(events), file, root, FileChangeKind.MODIFY);
        }
    }

    @Test
    void rescanRegistersNewSubdirectoriesRecursively() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));

        try (DirectoryWatcher watcher = newWatcher(root)) {
            watcher.buildInitialSnapshot();
            assertTrue(watcher.watchedDirectories().isEmpty(), "未建立监听前不应有已注册目录");

            Path level1 = Files.createDirectories(root.resolve("newpkg"));
            Path level2 = Files.createDirectories(level1.resolve("inner"));
            Path deepFile = Files.writeString(level2.resolve("Fresh.class"), "fresh");

            watcher.rescanAfterOverflow();

            Set<Path> watched = watcher.watchedDirectories();
            assertTrue(watched.contains(root), "根目录应被注册监听: " + watched);
            assertTrue(watched.contains(level1), "新一级子目录应被注册监听: " + watched);
            assertTrue(watched.contains(level2), "新二级子目录应被注册监听: " + watched);
            assertEquals(1, events.size(), "新子目录中的文件应补发 CREATE: " + events);
            assertChange(byPath(events), deepFile, root, FileChangeKind.CREATE);
        }
    }

    @Test
    void rescanSafelySkipsEmptyAndMissingRoots() throws Exception {
        Path emptyRoot = Files.createDirectories(tempDir.resolve("empty"));
        Path missingRoot = tempDir.resolve("missing");

        try (DirectoryWatcher watcher = newWatcher(emptyRoot, missingRoot)) {
            assertDoesNotThrow(watcher::buildInitialSnapshot);
            assertDoesNotThrow(watcher::rescanAfterOverflow);
            assertDoesNotThrow(watcher::rescanAfterOverflow);
            assertTrue(events.isEmpty(), "空/不存在根目录不应产生任何事件: " + events);
            assertFalse(watcher.watchedDirectories().contains(missingRoot), "不存在的根目录不应被注册");
        }
    }

    @Test
    void rescanIsolatesScanFailureToSinglePath() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Files.writeString(root.resolve("Keep.class"), "keep");
        Path lockedDir = Files.createDirectories(root.resolve("locked"));

        try (DirectoryWatcher watcher = newWatcher(root)) {
            watcher.buildInitialSnapshot();

            Path added = Files.writeString(root.resolve("Added.class"), "new");
            Runnable restore = restrictDirectoryListing(lockedDir);
            try {
                watcher.rescanAfterOverflow();
            } finally {
                restore.run();
            }

            Map<Path, FileChange> byPath = byPath(events);
            assertEquals(1, events.size(), "扫描异常应被隔离，其它文件仍应补发事件: " + events);
            assertChange(byPath, added, root, FileChangeKind.CREATE);
            assertTrue(Files.isDirectory(lockedDir), "被限制的目录仍应存在");
        }
    }

    @Test
    void normalEventsUpdateSnapshotSoRescanDoesNotDuplicate() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));

        try (DirectoryWatcher watcher = newWatcher(root)) {
            watcher.buildInitialSnapshot();

            // 正常 CREATE 事件路径
            Path created = Files.writeString(root.resolve("Normal.class"), "v1");
            watcher.handleFileEvent(root, created, FileChangeKind.CREATE);
            assertChange(byPath(events), created, root, FileChangeKind.CREATE);
            events.clear();
            watcher.rescanAfterOverflow();
            assertTrue(events.isEmpty(), "正常 CREATE 后 rescan 不应重复补发: " + events);

            // 正常 MODIFY 事件路径
            Files.writeString(created, "v2-longer");
            watcher.handleFileEvent(root, created, FileChangeKind.MODIFY);
            assertChange(byPath(events), created, root, FileChangeKind.MODIFY);
            events.clear();
            watcher.rescanAfterOverflow();
            assertTrue(events.isEmpty(), "正常 MODIFY 后 rescan 不应重复补发: " + events);

            // 正常 DELETE 事件路径
            Files.delete(created);
            watcher.handleFileEvent(root, created, FileChangeKind.DELETE);
            assertChange(byPath(events), created, root, FileChangeKind.DELETE);
            events.clear();
            watcher.rescanAfterOverflow();
            assertTrue(events.isEmpty(), "正常 DELETE 后 rescan 不应重复补发: " + events);
        }
    }

    @Test
    void repeatedRescanDoesNotRepeatEvents() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("classes"));
        Files.writeString(root.resolve("Base.class"), "base");

        try (DirectoryWatcher watcher = newWatcher(root)) {
            watcher.buildInitialSnapshot();
            Path added = Files.writeString(root.resolve("Added.class"), "new");

            watcher.rescanAfterOverflow();
            assertEquals(1, events.size(), "首次 rescan 应补发 CREATE: " + events);
            assertChange(byPath(events), added, root, FileChangeKind.CREATE);

            events.clear();
            watcher.rescanAfterOverflow();
            assertTrue(events.isEmpty(), "补发后快照已更新，二次 rescan 不应重复补发: " + events);
        }
    }

    private static Map<Path, FileChange> byPath(List<FileChange> changes) {
        Map<Path, FileChange> map = new LinkedHashMap<>();
        for (FileChange change : changes) {
            map.put(change.path(), change);
        }
        return map;
    }

    private static void assertChange(Map<Path, FileChange> byPath, Path path, Path root, FileChangeKind kind) {
        FileChange change = byPath.get(path);
        assertTrue(change != null, "缺少事件: " + path + "，实际事件: " + byPath.values());
        assertEquals(kind, change.kind(), "事件类型不符: " + change);
        assertEquals(root, change.root(), "root 应为监听根目录: " + change);
    }

    /**
     * 限制目录列举权限，用于制造真实的目录扫描异常；返回恢复原权限的动作。
     */
    private static Runnable restrictDirectoryListing(Path dir) throws IOException {
        AclFileAttributeView aclView = Files.getFileAttributeView(dir, AclFileAttributeView.class);
        if (aclView != null) {
            List<AclEntry> original = new ArrayList<>(aclView.getAcl());
            AclEntry deny = AclEntry.newBuilder()
                    .setType(AclEntryType.DENY)
                    .setPrincipal(aclView.getOwner())
                    .setPermissions(EnumSet.of(AclEntryPermission.LIST_DIRECTORY))
                    .build();
            List<AclEntry> modified = new ArrayList<>(original);
            modified.add(0, deny);
            aclView.setAcl(modified);
            return () -> {
                try {
                    aclView.setAcl(original);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            };
        }
        PosixFileAttributeView posixView = Files.getFileAttributeView(dir, PosixFileAttributeView.class);
        if (posixView != null) {
            Set<PosixFilePermission> original = EnumSet.copyOf(posixView.readAttributes().permissions());
            posixView.setPermissions(EnumSet.noneOf(PosixFilePermission.class));
            return () -> {
                try {
                    posixView.setPermissions(original);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            };
        }
        Assumptions.assumeTrue(false, "当前文件系统不支持 ACL 或 POSIX 权限，无法制造目录扫描异常");
        return () -> {
        };
    }
}
