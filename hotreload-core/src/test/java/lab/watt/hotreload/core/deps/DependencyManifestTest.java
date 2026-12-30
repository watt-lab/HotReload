package lab.watt.hotreload.core.deps;

import lab.watt.hotreload.core.deps.DependencyManifest.MergeResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DependencyManifest 测试：清单文本解析（注释/空行/BOM/坏行/去重）、读取缺失文件安全、
 * 合并（首次基线、保留已有行、只追加新增、重复合并无变化）。
 */
class DependencyManifestTest {

    @TempDir
    Path tempDir;

    @Test
    void parseIgnoresCommentsBlankBadLinesAndDeduplicates() {
        Path a = tempDir.resolve("libs/a.jar").toAbsolutePath().normalize();
        Path b = tempDir.resolve("libs/b.JAR").toAbsolutePath().normalize();
        String text = "\uFEFF# comment line\n"
                + "\n"
                + "  " + a + "  \n"
                + a + "\n"
                + "relative/c.jar\n"
                + tempDir.resolve("libs/notes.txt").toAbsolutePath() + "\n"
                + "bad\0line.jar\n"
                + "   # indented comment\n"
                + b + "\n";

        List<Path> parsed = DependencyManifest.parse(text);

        assertEquals(List.of(a, b), parsed, "应只保留合法绝对 jar 路径并按出现顺序去重");
        assertEquals(List.of(a), DependencyManifest.parse("\uFEFF" + a + "\n"), "首行 BOM 应被去掉");
        assertTrue(DependencyManifest.parse(null).isEmpty());
        assertTrue(DependencyManifest.parse("").isEmpty());
    }

    @Test
    void readReturnsEmptyForMissingFileAndParsesExistingFile() throws Exception {
        Path missing = tempDir.resolve("no-such-manifest.txt");
        assertTrue(DependencyManifest.read(missing).isEmpty(), "清单缺失应安全返回空列表");
        assertTrue(DependencyManifest.read(null).isEmpty());

        Path jar = tempDir.resolve("libs/read.jar").toAbsolutePath().normalize();
        Path manifest = tempDir.resolve(DependencyManifest.FILE_NAME);
        Files.writeString(manifest, "# header\n" + jar + "\n", StandardCharsets.UTF_8);

        assertEquals(List.of(jar), DependencyManifest.read(manifest));
    }

    @Test
    void mergeBuildsBaselineWithHeaderForEmptyExistingText() {
        Path a = tempDir.resolve("libs/a.jar").toAbsolutePath().normalize();
        Path b = tempDir.resolve("libs/b.jar").toAbsolutePath().normalize();

        MergeResult result = DependencyManifest.merge(null, List.of(a, b));

        assertTrue(result.changed());
        assertEquals(List.of(a, b), result.added());
        String expected = DependencyManifest.HEADER + "\n" + a + "\n" + b + "\n";
        assertEquals(expected, result.content());
        assertEquals(result, DependencyManifest.merge("", List.of(a, b)));
        assertEquals(result, DependencyManifest.merge("  \n\n", List.of(a, b)));
    }

    @Test
    void mergeKeepsExistingLinesAndAppendsOnlyNewJarPaths() {
        Path a = tempDir.resolve("libs/a.jar").toAbsolutePath().normalize();
        Path b = tempDir.resolve("libs/b.jar").toAbsolutePath().normalize();
        Path txt = tempDir.resolve("libs/notes.txt").toAbsolutePath().normalize();
        Path relative = Path.of("relative/c.jar");
        String existing = "# user comment\n" + a;

        MergeResult result = DependencyManifest.merge(existing,
                Arrays.asList(a, b, b, txt, relative, null));

        assertTrue(result.changed());
        assertEquals(List.of(b), result.added(), "已有路径、重复、非 jar、相对路径与 null 都应被忽略");
        assertEquals(existing + "\n" + b + "\n", result.content(), "已有注释与路径行应原样保留");

        MergeResult again = DependencyManifest.merge(result.content(), List.of(a, b));
        assertFalse(again.changed(), "清单已包含全部 jar 时不应有变化");
        assertEquals(result.content(), again.content());
        assertTrue(again.added().isEmpty());
    }

    @Test
    void mergeWithoutCandidatesOrWithOnlyInvalidCandidatesKeepsExistingText() {
        Path a = tempDir.resolve("libs/a.jar").toAbsolutePath().normalize();
        Path txt = tempDir.resolve("libs/notes.txt").toAbsolutePath().normalize();
        String existing = "# header\n" + a + "\n";

        MergeResult empty = DependencyManifest.merge(existing, List.of());
        assertFalse(empty.changed());
        assertEquals(existing, empty.content());
        assertTrue(empty.added().isEmpty());

        MergeResult invalid = DependencyManifest.merge(existing, Arrays.asList(null, txt, Path.of("rel.jar")));
        assertFalse(invalid.changed());
        assertEquals(existing, invalid.content());
        assertTrue(invalid.added().isEmpty());
    }
}
