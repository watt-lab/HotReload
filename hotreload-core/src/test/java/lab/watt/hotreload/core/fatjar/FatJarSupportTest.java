package lab.watt.hotreload.core.fatjar;

import lab.watt.hotreload.core.HotReloadConfig;
import lab.watt.hotreload.core.watch.FileChange;
import lab.watt.hotreload.core.watch.FileChangeKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FatJarSupport 纯逻辑测试：fat-jar 检测、BOOT-INF/classes 解压、快照与 diff。
 */
class FatJarSupportTest {

    @TempDir
    Path tempDir;

    @Test
    void detectsAndExtractsSpringBootFatJar() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        byte[] classBytes = {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 1, 2, 3};
        byte[] resource = "app.name=demo".getBytes(StandardCharsets.UTF_8);
        entries.put("BOOT-INF/classes/com/example/Foo.class", classBytes);
        entries.put("BOOT-INF/classes/application.properties", resource);
        entries.put("BOOT-INF/lib/dep.jar", new byte[]{1, 2, 3});
        entries.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0".getBytes(StandardCharsets.UTF_8));
        Path jar = writeJar(tempDir.resolve("app.jar"), entries);

        assertTrue(FatJarSupport.isFatJar(jar));
        assertEquals(jar.toAbsolutePath().normalize(),
                FatJarSupport.detect(null, "lib/other.jar" + File.pathSeparator + jar).orElseThrow());
        assertEquals(jar.toAbsolutePath().normalize(),
                FatJarSupport.detect(jar, "").orElseThrow());

        Path out = tempDir.resolve("out");
        Map<String, FatJarSupport.EntrySnapshot> snapshot = FatJarSupport.extract(jar, out);

        assertEquals(Set.of("com/example/Foo.class", "application.properties"), snapshot.keySet());
        assertArrayEquals(classBytes, Files.readAllBytes(out.resolve("com/example/Foo.class")));
        assertArrayEquals(resource, Files.readAllBytes(out.resolve("application.properties")));
        FatJarSupport.EntrySnapshot foo = snapshot.get("com/example/Foo.class");
        assertEquals(classBytes.length, foo.size());
        assertEquals(crc32(classBytes), foo.crc32());
        assertFalse(Files.exists(out.resolve("dep.jar")), "BOOT-INF/lib 不应被解压");
        assertFalse(Files.exists(out.resolve("META-INF/MANIFEST.MF")), "非 BOOT-INF/classes 条目不应被解压");
    }

    @Test
    void plainJarIsNotRecognizedAsFatJar() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("com/example/Foo.class", new byte[]{1, 2, 3});
        entries.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0".getBytes(StandardCharsets.UTF_8));
        Path jar = writeJar(tempDir.resolve("plain.jar"), entries);

        assertFalse(FatJarSupport.isFatJar(jar));
        assertTrue(FatJarSupport.isFatJar(tempDir.resolve("missing.jar")) == false);
        assertTrue(FatJarSupport.detect(null, jar.toString()).isEmpty());
        assertTrue(FatJarSupport.detect(jar, null).isEmpty());
        assertTrue(FatJarSupport.detect(null, null).isEmpty());
    }

    @Test
    void corruptOrTruncatedZipIsHandledSafely() throws Exception {
        Path notZip = Files.writeString(tempDir.resolve("broken.jar"), "not a zip file");
        assertFalse(FatJarSupport.isFatJar(notZip));
        assertTrue(FatJarSupport.detect(null, notZip.toString()).isEmpty());
        assertThrows(IOException.class, () -> FatJarSupport.extract(notZip, tempDir.resolve("out-broken")));

        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("BOOT-INF/classes/A.class", new byte[]{1, 2, 3});
        Path valid = writeJar(tempDir.resolve("valid.jar"), entries);
        byte[] all = Files.readAllBytes(valid);
        Path truncated = Files.write(tempDir.resolve("truncated.jar"), Arrays.copyOf(all, all.length / 2));
        assertFalse(FatJarSupport.isFatJar(truncated));
        assertTrue(FatJarSupport.detect(null, truncated.toString()).isEmpty());
        assertThrows(IOException.class, () -> FatJarSupport.extract(truncated, tempDir.resolve("out-truncated")));
    }

    @Test
    void extractSkipsUnsafeEntriesOutsideRoot() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("BOOT-INF/classes/../evil.txt", "evil".getBytes(StandardCharsets.UTF_8));
        entries.put("BOOT-INF/classes/ok.txt", "ok".getBytes(StandardCharsets.UTF_8));
        Path jar = writeJar(tempDir.resolve("unsafe.jar"), entries);

        Path out = tempDir.resolve("classes");
        Map<String, FatJarSupport.EntrySnapshot> snapshot = FatJarSupport.extract(jar, out);

        assertEquals(Set.of("ok.txt"), snapshot.keySet());
        assertFalse(Files.exists(out.resolve("evil.txt")));
        assertFalse(Files.exists(out.getParent().resolve("evil.txt")));
    }

    @Test
    void diffEmitsCreateModifyDeleteAndSkipsUnchanged() {
        Path root = tempDir.resolve("classes").toAbsolutePath().normalize();
        FatJarSupport.EntrySnapshot a1 = new FatJarSupport.EntrySnapshot(10, 100);
        FatJarSupport.EntrySnapshot a2 = new FatJarSupport.EntrySnapshot(12, 200);
        FatJarSupport.EntrySnapshot b = new FatJarSupport.EntrySnapshot(5, 50);
        FatJarSupport.EntrySnapshot x = new FatJarSupport.EntrySnapshot(7, 70);
        FatJarSupport.EntrySnapshot c = new FatJarSupport.EntrySnapshot(3, 30);

        Map<String, FatJarSupport.EntrySnapshot> previous = new LinkedHashMap<>();
        previous.put("a/A.class", a1);
        previous.put("b/B.class", b);
        previous.put("res/x.txt", x);
        Map<String, FatJarSupport.EntrySnapshot> current = new LinkedHashMap<>();
        current.put("a/A.class", a2);
        current.put("b/B.class", b);
        current.put("com/example/C.class", c);

        List<FileChange> changes = FatJarSupport.diff(previous, current, root);

        assertEquals(3, changes.size(), changes.toString());
        assertEquals(FileChangeKind.MODIFY, changes.get(0).kind());
        assertEquals(root.resolve("a/A.class"), changes.get(0).path());
        assertEquals(root, changes.get(0).root());
        assertEquals(FileChangeKind.CREATE, changes.get(1).kind());
        assertEquals(root.resolve("com/example/C.class"), changes.get(1).path());
        assertEquals(root, changes.get(1).root());
        assertEquals(FileChangeKind.DELETE, changes.get(2).kind());
        assertEquals(root.resolve("res/x.txt"), changes.get(2).path());
        assertEquals(root, changes.get(2).root());
        assertTrue(FatJarSupport.diff(current, current, root).isEmpty(), "无变化时不应产出任何事件");
    }

    @Test
    void configReadsFatJarPathFromSystemProperty() {
        assertNull(HotReloadConfig.load().fatJarPath());
        System.setProperty("hotreload.fatjar", "D:/tmp/app.jar");
        try {
            assertEquals(Path.of("D:/tmp/app.jar").toAbsolutePath().normalize(),
                    HotReloadConfig.load().fatJarPath());
        } finally {
            System.clearProperty("hotreload.fatjar");
        }
    }

    private static Path writeJar(Path jar, Map<String, byte[]> entries) throws IOException {
        Set<String> dirs = new LinkedHashSet<>();
        for (String name : entries.keySet()) {
            int idx = name.lastIndexOf('/');
            if (idx < 0) {
                continue;
            }
            String dir = name.substring(0, idx + 1);
            StringBuilder prefix = new StringBuilder();
            for (String segment : dir.split("/")) {
                if (segment.isEmpty()) {
                    continue;
                }
                prefix.append(segment).append('/');
                dirs.add(prefix.toString());
            }
        }
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (String dir : dirs) {
                out.putNextEntry(new ZipEntry(dir));
                out.closeEntry();
            }
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return jar;
    }

    private static long crc32(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }
}
