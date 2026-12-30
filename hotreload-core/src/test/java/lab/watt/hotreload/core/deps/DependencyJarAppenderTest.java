package lab.watt.hotreload.core.deps;

import lab.watt.hotreload.core.deps.DependencyJarAppender.AppendResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DependencyJarAppender 测试：正常追加与去重、跳过不存在/非 jar、null/空输入安全、
 * UnsupportedOperationException 降级、单文件失败隔离与失败后可重试。
 */
class DependencyJarAppenderTest {

    @TempDir
    Path tempDir;

    private final StubInstrumentation stub = new StubInstrumentation();

    @AfterEach
    void tearDown() {
        stub.closeAll();
    }

    @Test
    void appendsExistingJarsAndDeduplicatesByNormalizedPath() throws Exception {
        Path a = DepsTestSupport.writeJar(tempDir.resolve("a.jar"), "a");
        Path b = DepsTestSupport.writeJar(tempDir.resolve("b.JAR"), "b");
        DependencyJarAppender appender = new DependencyJarAppender();

        AppendResult first = appender.append(stub.proxy(), List.of(a, b));

        assertEquals(List.of(DepsTestSupport.normalized(a), DepsTestSupport.normalized(b)), first.appended());
        assertTrue(first.duplicates().isEmpty());
        assertTrue(first.skipped().isEmpty());
        assertTrue(first.failed().isEmpty());
        assertEquals(List.of("a.jar", "b.JAR"), stub.appendedNames(), "大写扩展名也应识别并追加");
        assertEquals(2, stub.appendCount());
        assertEquals(Set.copyOf(List.of(DepsTestSupport.normalized(a), DepsTestSupport.normalized(b))),
                appender.appendedJars());

        // 同一规范化路径（含带 "." 的等价写法）再次传入应去重，不再调用 appendToSystemClassLoaderSearch
        Path equivalent = tempDir.resolve(".").resolve("a.jar");
        AppendResult second = appender.append(stub.proxy(), List.of(DepsTestSupport.normalized(a), equivalent));

        assertTrue(second.appended().isEmpty());
        assertEquals(List.of(DepsTestSupport.normalized(a), DepsTestSupport.normalized(a)), second.duplicates());
        assertEquals(2, stub.attemptCount(), "重复路径不应再次调用 appendToSystemClassLoaderSearch");
    }

    @Test
    void skipsMissingDirectoryNonJarAndIsolatesInvalidJar() throws Exception {
        Path jar = DepsTestSupport.writeJar(tempDir.resolve("ok.jar"), "ok");
        Path missing = tempDir.resolve("missing.jar");
        Path dirNamedJar = Files.createDirectory(tempDir.resolve("dir.jar"));
        Path txt = Files.writeString(tempDir.resolve("notes.txt"), "not a jar");
        Path noExt = Files.writeString(tempDir.resolve("lib"), "no ext");
        Path brokenJar = Files.writeString(tempDir.resolve("broken.jar"), "not a zip content");
        DependencyJarAppender appender = new DependencyJarAppender();

        AppendResult result = appender.append(stub.proxy(),
                Arrays.asList(jar, missing, dirNamedJar, txt, noExt, null, brokenJar));

        assertEquals(List.of(DepsTestSupport.normalized(jar)), result.appended());
        assertEquals(List.of(
                DepsTestSupport.normalized(missing),
                DepsTestSupport.normalized(dirNamedJar),
                DepsTestSupport.normalized(txt),
                DepsTestSupport.normalized(noExt)), result.skipped());
        assertEquals(List.of(DepsTestSupport.normalized(brokenJar)), result.failed(), "损坏 jar 打开失败应隔离到 failed");
        assertEquals(List.of("ok.jar"), stub.appendedNames());
        assertEquals(1, stub.attemptCount());
    }

    @Test
    void nullAndEmptyInputsAreSafe() throws Exception {
        Path jar = DepsTestSupport.writeJar(tempDir.resolve("a.jar"), "a");
        DependencyJarAppender appender = new DependencyJarAppender();

        AppendResult nullInstrumentation = assertDoesNotThrow(() -> appender.append(null, List.of(jar)));
        assertTrue(nullInstrumentation.appended().isEmpty());
        assertTrue(nullInstrumentation.failed().isEmpty());
        assertTrue(appender.appendedJars().isEmpty(), "instrumentation 为 null 时不应记为已追加");
        assertEquals(0, stub.attemptCount());

        assertTrue(assertDoesNotThrow(
                () -> appender.append(stub.proxy(), (Collection<Path>) null)).appended().isEmpty());
        assertTrue(assertDoesNotThrow(
                () -> appender.append(stub.proxy(), List.of())).appended().isEmpty());
        assertTrue(assertDoesNotThrow(
                () -> appender.append(stub.proxy(), (Path) null)).appended().isEmpty());

        // 后续恢复正常 instrumentation 时仍可追加同一 jar（null 调用未污染状态）
        AppendResult recovered = appender.append(stub.proxy(), jar);
        assertEquals(List.of(DepsTestSupport.normalized(jar)), recovered.appended());
        assertEquals(1, stub.appendCount());
    }

    @Test
    void unsupportedSystemClassLoaderDegradesWithoutThrowingAndIsNotRetried() throws Exception {
        Path a = DepsTestSupport.writeJar(tempDir.resolve("a.jar"), "a");
        StubInstrumentation rejecting = new StubInstrumentation().unsupportedAll();
        DependencyJarAppender appender = new DependencyJarAppender();

        AppendResult first = assertDoesNotThrow(() -> appender.append(rejecting.proxy(), List.of(a)));

        assertEquals(List.of(DepsTestSupport.normalized(a)), first.unsupported());
        assertTrue(first.failed().isEmpty(), "UnsupportedOperationException 应归入 unsupported 而非可重试失败");
        assertTrue(first.appended().isEmpty());
        assertTrue(appender.appendedJars().isEmpty());
        assertEquals(1, rejecting.attemptCount());

        // 再次传入同一 jar 不再重复尝试
        AppendResult second = assertDoesNotThrow(() -> appender.append(rejecting.proxy(), List.of(a)));
        assertEquals(List.of(DepsTestSupport.normalized(a)), second.unsupported());
        assertTrue(second.failed().isEmpty());
        assertEquals(1, rejecting.attemptCount(), "不支持的 jar 后续不应重复调用 appendToSystemClassLoaderSearch");
    }

    @Test
    void singleJarFailureDoesNotBlockOthersInSameBatch() throws Exception {
        Path bad = DepsTestSupport.writeJar(tempDir.resolve("bad.jar"), "bad");
        Path good = DepsTestSupport.writeJar(tempDir.resolve("good.jar"), "good");
        stub.unsupportedFor("bad.jar");
        DependencyJarAppender appender = new DependencyJarAppender();

        AppendResult result = appender.append(stub.proxy(), List.of(bad, good));

        assertEquals(List.of(DepsTestSupport.normalized(good)), result.appended());
        assertEquals(List.of(DepsTestSupport.normalized(bad)), result.unsupported());
        assertEquals(List.of("good.jar"), stub.appendedNames());
        assertEquals(2, stub.attemptCount());
    }

    @Test
    void transientlyInvalidJarIsRetriedAfterBeingRewritten() throws Exception {
        Path late = tempDir.resolve("late.jar");
        Files.writeString(late, "still downloading");
        DependencyJarAppender appender = new DependencyJarAppender();

        AppendResult first = appender.append(stub.proxy(), List.of(late));
        assertEquals(List.of(DepsTestSupport.normalized(late)), first.failed());
        assertTrue(first.hasRetryableFailures());
        assertTrue(first.appended().isEmpty());
        assertEquals(0, stub.attemptCount());

        DepsTestSupport.writeJar(late, "complete");
        AppendResult second = appender.append(stub.proxy(), List.of(late));
        assertEquals(List.of(DepsTestSupport.normalized(late)), second.appended());
        assertFalse(second.hasRetryableFailures());
        assertEquals(1, stub.appendCount());
    }
}
