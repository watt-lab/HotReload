package lab.watt.hotreload.core.fatjar;

import lab.watt.hotreload.core.watch.FileChange;
import lab.watt.hotreload.core.watch.FileChangeKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FatJarWatcher 测试：解压回放、diff 事件、半成品 jar 隔离与真实目录监听。
 */
class FatJarWatcherTest {

    @TempDir
    Path tempDir;

    @Test
    void reloadFromJarWritesChangesAndEmitsFileChanges() throws Exception {
        Path jar = tempDir.resolve("app.jar");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        byte[] foo1 = {1, 2, 3};
        byte[] res1 = "v1".getBytes(StandardCharsets.UTF_8);
        entries.put("BOOT-INF/classes/com/example/Foo.class", foo1);
        entries.put("BOOT-INF/classes/application.properties", res1);
        entries.put("BOOT-INF/classes/old/Obsolete.class", new byte[]{9});
        writeJar(jar, entries);

        Path classes = tempDir.resolve("classes");
        Path root = classes.toAbsolutePath().normalize();
        Map<String, FatJarSupport.EntrySnapshot> snapshot = FatJarSupport.extract(jar, classes);
        List<FileChange> events = Collections.synchronizedList(new ArrayList<>());

        try (FatJarWatcher watcher = new FatJarWatcher(jar, classes, snapshot, 50L, events::add)) {
            byte[] foo2 = {4, 5, 6, 7};
            byte[] bar = {8, 8};
            byte[] res2 = "v2-longer".getBytes(StandardCharsets.UTF_8);
            entries.put("BOOT-INF/classes/com/example/Foo.class", foo2);
            entries.put("BOOT-INF/classes/com/example/Bar.class", bar);
            entries.put("BOOT-INF/classes/application.properties", res2);
            entries.remove("BOOT-INF/classes/old/Obsolete.class");
            writeJar(jar, entries);

            assertTrue(watcher.reloadFromJar());

            assertArrayEquals(foo2, Files.readAllBytes(classes.resolve("com/example/Foo.class")));
            assertArrayEquals(bar, Files.readAllBytes(classes.resolve("com/example/Bar.class")));
            assertArrayEquals(res2, Files.readAllBytes(classes.resolve("application.properties")));
            assertFalse(Files.exists(classes.resolve("old/Obsolete.class")), "删除的条目应同步删除文件");

            assertEquals(4, events.size(), events.toString());
            assertChange(events, root, "application.properties", FileChangeKind.MODIFY);
            assertChange(events, root, "com/example/Bar.class", FileChangeKind.CREATE);
            assertChange(events, root, "com/example/Foo.class", FileChangeKind.MODIFY);
            assertChange(events, root, "old/Obsolete.class", FileChangeKind.DELETE);

            events.clear();
            assertTrue(watcher.reloadFromJar(), "无变化时应可正常读取且不产生事件");
            assertTrue(events.isEmpty(), "未变化的 jar 不应重复发事件: " + events);
            assertEquals(3, watcher.snapshot().size());
        }
    }

    @Test
    void bootInfLibChangeTriggersRestartCallbackOnlyOnce() throws Exception {
        Path jar = tempDir.resolve("app.jar");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("BOOT-INF/classes/com/example/Foo.class", new byte[]{1, 2, 3});
        entries.put("BOOT-INF/lib/dep-a.jar", new byte[]{10, 20});
        writeJar(jar, entries);

        Path classes = tempDir.resolve("classes");
        Map<String, FatJarSupport.EntrySnapshot> snapshot = FatJarSupport.extract(jar, classes);
        List<FileChange> events = new ArrayList<>();
        AtomicInteger libChanges = new AtomicInteger();

        try (FatJarWatcher watcher = new FatJarWatcher(jar, classes, snapshot, 50L,
                events::add, libChanges::incrementAndGet)) {
            assertTrue(watcher.reloadFromJar());
            assertEquals(0, libChanges.get(), "依赖未变化时不应触发重启回调");
            assertTrue(events.isEmpty());

            entries.put("BOOT-INF/lib/dep-a.jar", new byte[]{30, 40, 50});
            writeJar(jar, entries);
            assertTrue(watcher.reloadFromJar());
            assertEquals(1, libChanges.get(), "BOOT-INF/lib 依赖变化应触发 Fast Restart 回调");
            assertTrue(events.isEmpty(), "依赖 jar 变化不应回放为 class/resource 事件: " + events);

            assertTrue(watcher.reloadFromJar());
            assertEquals(1, libChanges.get(), "相同依赖快照不应重复触发重启");
        }
    }

    @Test
    void corruptRebuildIsIgnoredAndNextValidRebuildApplied() throws Exception {
        Path jar = tempDir.resolve("app.jar");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        byte[] foo1 = {1, 2, 3};
        entries.put("BOOT-INF/classes/com/example/Foo.class", foo1);
        writeJar(jar, entries);

        Path classes = tempDir.resolve("classes");
        Map<String, FatJarSupport.EntrySnapshot> snapshot = FatJarSupport.extract(jar, classes);
        List<FileChange> events = new ArrayList<>();

        try (FatJarWatcher watcher = new FatJarWatcher(jar, classes, snapshot, 50L, events::add)) {
            Files.writeString(jar, "half-written jar content");
            assertFalse(watcher.reloadFromJar(), "半成品/损坏 jar 本轮应被忽略");
            assertTrue(events.isEmpty());
            assertArrayEquals(foo1, Files.readAllBytes(classes.resolve("com/example/Foo.class")));

            byte[] foo2 = {7, 7, 7};
            entries.put("BOOT-INF/classes/com/example/Foo.class", foo2);
            writeJar(jar, entries);
            assertTrue(watcher.reloadFromJar());
            assertEquals(1, events.size(), events.toString());
            assertChange(events, classes.toAbsolutePath().normalize(), "com/example/Foo.class", FileChangeKind.MODIFY);
            assertArrayEquals(foo2, Files.readAllBytes(classes.resolve("com/example/Foo.class")));
        }
    }

    @Test
    void watcherDetectsRebuiltJarOnDisk() throws Exception {
        Path jar = tempDir.resolve("app.jar");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        byte[] foo1 = {1, 2, 3};
        entries.put("BOOT-INF/classes/com/example/Foo.class", foo1);
        writeJar(jar, entries);

        Path classes = tempDir.resolve("classes");
        Map<String, FatJarSupport.EntrySnapshot> snapshot = FatJarSupport.extract(jar, classes);
        CountDownLatch latch = new CountDownLatch(1);
        List<FileChange> events = Collections.synchronizedList(new ArrayList<>());

        try (FatJarWatcher watcher = new FatJarWatcher(jar, classes, snapshot, 50L, change -> {
            events.add(change);
            if (change.kind() == FileChangeKind.MODIFY
                    && "Foo.class".equals(change.path().getFileName().toString())) {
                latch.countDown();
            }
        })) {
            watcher.start();
            byte[] foo2 = {9, 8, 7, 6};
            entries.put("BOOT-INF/classes/com/example/Foo.class", foo2);
            Path rebuilt = tempDir.resolve("app.jar.tmp");
            writeJar(rebuilt, entries);
            Files.move(rebuilt, jar, StandardCopyOption.REPLACE_EXISTING);

            assertTrue(latch.await(5, TimeUnit.SECONDS), "应检测到 fat-jar 重建并发出 MODIFY 事件: " + events);
            assertArrayEquals(foo2, Files.readAllBytes(classes.resolve("com/example/Foo.class")));
        }
    }

    @Test
    void watcherSurvivesCorruptWriteAndAppliesValidRebuild() throws Exception {
        Path jar = tempDir.resolve("app.jar");
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("BOOT-INF/classes/com/example/Foo.class", new byte[]{1, 2, 3});
        writeJar(jar, entries);

        Path classes = tempDir.resolve("classes");
        Map<String, FatJarSupport.EntrySnapshot> snapshot = FatJarSupport.extract(jar, classes);
        CountDownLatch latch = new CountDownLatch(1);
        List<FileChange> events = Collections.synchronizedList(new ArrayList<>());

        try (FatJarWatcher watcher = new FatJarWatcher(jar, classes, snapshot, 50L, change -> {
            events.add(change);
            if ("Foo.class".equals(change.path().getFileName().toString())) {
                latch.countDown();
            }
        })) {
            watcher.start();
            Files.writeString(jar, "broken");
            byte[] foo2 = {5, 6, 7};
            entries.put("BOOT-INF/classes/com/example/Foo.class", foo2);
            Path rebuilt = tempDir.resolve("app.jar.tmp");
            writeJar(rebuilt, entries);
            Files.move(rebuilt, jar, StandardCopyOption.REPLACE_EXISTING);

            assertTrue(latch.await(5, TimeUnit.SECONDS), "损坏写入后线程应继续存活并应用后续正常重建: " + events);
            assertArrayEquals(foo2, Files.readAllBytes(classes.resolve("com/example/Foo.class")));
        }
    }

    private static void assertChange(List<FileChange> events, Path root, String relative, FileChangeKind kind) {
        Path expected = root.resolve(relative);
        FileChange matched = null;
        for (FileChange change : events) {
            if (change.path().equals(expected)) {
                matched = change;
                break;
            }
        }
        assertNotNull(matched, "缺少路径事件 " + expected + "，实际: " + events);
        assertEquals(kind, matched.kind(), "事件类型不符: " + matched);
        assertEquals(root, matched.root(), "root 应为解压 classes 根目录: " + matched);
    }

    private static Path writeJar(Path jar, Map<String, byte[]> entries) throws IOException {
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("BOOT-INF/classes/"));
            out.closeEntry();
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return jar;
    }
}
