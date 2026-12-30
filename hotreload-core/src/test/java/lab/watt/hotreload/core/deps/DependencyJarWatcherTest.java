package lab.watt.hotreload.core.deps;

import lab.watt.hotreload.core.deps.DependencyJarAppender.AppendResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DependencyJarWatcher 测试：启动时追加已有 jar、运行中新放 jar 被追加、同路径覆盖不重复追加、
 * 半成品 jar 自动重试、非 jar 忽略、目录不存在安全跳过、close 幂等与监听线程退出；
 * 以及依赖清单 hotreload-deps.txt 的启动解析、运行中创建/修改/原子替换触发追加、坏行与缺失安全。
 */
class DependencyJarWatcherTest {

    @TempDir
    Path tempDir;

    private StubInstrumentation stub;
    private DependencyJarWatcher watcher;

    @AfterEach
    void tearDown() {
        if (watcher != null) {
            watcher.close();
        }
        if (stub != null) {
            stub.closeAll();
        }
    }

    @Test
    void appendsExistingJarsOnStart() throws Exception {
        Path deps = Files.createDirectories(tempDir.resolve("deps"));
        Path existing = DepsTestSupport.writeJar(deps.resolve("existing.jar"), "existing");
        stub = new StubInstrumentation();
        watcher = new DependencyJarWatcher(stub.proxy(), deps, 50L);

        watcher.start();

        assertEquals(List.of("existing.jar"), stub.appendedNames());
        assertTrue(watcher.appender().appendedJars().contains(DepsTestSupport.normalized(existing)));
    }

    @Test
    void appendsJarAddedWhileRunningAndDoesNotReappendSamePath() throws Exception {
        Path deps = Files.createDirectories(tempDir.resolve("deps"));
        stub = new StubInstrumentation();
        List<AppendResult> results = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch appended = new CountDownLatch(1);
        watcher = new DependencyJarWatcher(stub.proxy(), deps, 50L, result -> {
            results.add(result);
            if (result.appendedAny()) {
                appended.countDown();
            }
        });
        watcher.start();
        assertTrue(stub.appendedNames().isEmpty(), "空目录启动时不应追加任何 jar");

        Path late = DepsTestSupport.writeJar(deps.resolve("late.jar"), "late");

        assertTrue(appended.await(5, TimeUnit.SECONDS), "运行中新放入的 jar 应被追加: " + results);
        assertEquals(List.of("late.jar"), stub.appendedNames());
        assertEquals(1, stub.appendCount());

        // 同一路径 jar 被覆盖重写：仍会触发扫描，但已追加过，不应重复调用 appendToSystemClassLoaderSearch
        int scansBefore = results.size();
        DepsTestSupport.writeJar(late, "late-v2-with-longer-content");
        DepsTestSupport.waitUntil(() -> results.size() > scansBefore, 5000L,
                "覆盖重写后应触发新的扫描: " + results);
        assertEquals(1, stub.attemptCount(), "同一规范化路径只应尝试追加一次");
        assertTrue(results.get(results.size() - 1).duplicates().contains(DepsTestSupport.normalized(late)),
                "覆盖重写后应作为重复路径跳过: " + results.get(results.size() - 1));
    }

    @Test
    void ignoresNonJarFilesWhileWatching() throws Exception {
        Path deps = Files.createDirectories(tempDir.resolve("deps"));
        stub = new StubInstrumentation();
        watcher = new DependencyJarWatcher(stub.proxy(), deps, 50L);
        watcher.start();

        Files.writeString(deps.resolve("readme.txt"), "ignore me");
        Files.createDirectories(deps.resolve("subdir"));
        DepsTestSupport.writeJar(deps.resolve("real.jar"), "real");

        DepsTestSupport.waitUntil(() -> stub.appendedNames().contains("real.jar"), 5000L,
                "应只追加 .jar 文件: " + stub.appendedNames());
        assertEquals(List.of("real.jar"), stub.appendedNames());
    }

    @Test
    void retriesTransientlyBrokenJarAndAppendsOnceValid() throws Exception {
        Path deps = Files.createDirectories(tempDir.resolve("deps"));
        Path jar = deps.resolve("late.jar");
        Files.writeString(jar, "half-written");
        stub = new StubInstrumentation();
        watcher = new DependencyJarWatcher(stub.proxy(), deps, 50L);

        watcher.start();
        assertTrue(stub.appendedNames().isEmpty(), "半成品 jar 打开失败不应被追加");

        DepsTestSupport.writeJar(jar, "complete");

        DepsTestSupport.waitUntil(() -> stub.appendedNames().contains("late.jar"), 5000L,
                "半成品 jar 写完后应被重试追加: " + stub.appendedNames());
        assertEquals(List.of("late.jar"), stub.appendedNames());
        assertEquals(1, stub.appendCount());
    }

    @Test
    void missingDependencyDirectoryIsSkippedSafely() {
        Path missing = tempDir.resolve("no-such-deps");
        stub = new StubInstrumentation();
        watcher = new DependencyJarWatcher(stub.proxy(), missing, 50L);

        assertDoesNotThrow(watcher::start);

        assertNull(watcher.workerThread(), "目录不存在时不应启动监听线程");
        assertEquals(0, stub.attemptCount());
        assertDoesNotThrow(watcher::close);
    }

    @Test
    void closeIsIdempotentAndStopsWatcherThread() throws Exception {
        Path deps = Files.createDirectories(tempDir.resolve("deps"));
        stub = new StubInstrumentation();
        watcher = new DependencyJarWatcher(stub.proxy(), deps, 50L);

        watcher.start();
        Thread worker = watcher.workerThread();
        assertNotNull(worker, "目录存在时应启动后台监听线程");
        assertEquals("hotreload-deps-watcher", worker.getName());
        assertTrue(worker.isDaemon(), "监听线程应为 daemon");
        assertTrue(worker.isAlive());

        watcher.close();
        worker.join(2000L);
        assertFalse(worker.isAlive(), "close 后监听线程应干净退出");

        assertDoesNotThrow(watcher::close, "重复 close 应幂等");
        assertDoesNotThrow(watcher::close);
        assertFalse(worker.isAlive());
        assertTrue(Thread.getAllStackTraces().keySet().stream()
                .noneMatch(t -> t == worker), "监听线程不应残留");
    }

    @Test
    void appendsManifestJarsOnStartAndIgnoresBadLines() throws Exception {
        Path deps = Files.createDirectories(tempDir.resolve("deps"));
        Path libs = Files.createDirectories(tempDir.resolve("libs"));
        Path a = DepsTestSupport.writeJar(libs.resolve("a.jar"), "a");
        Path b = DepsTestSupport.writeJar(libs.resolve("b.JAR"), "b");
        Path missing = libs.resolve("missing.jar");
        Path txt = Files.writeString(libs.resolve("notes.txt"), "not a jar");
        String manifest = "\uFEFF# dependency manifest\n"
                + "\n"
                + "  " + a.toAbsolutePath() + "  \n"
                + missing.toAbsolutePath() + "\n"
                + txt.toAbsolutePath() + "\n"
                + "relative/c.jar\n"
                + "bad\0line.jar\n"
                + b.toAbsolutePath() + "\n"
                + a.toAbsolutePath() + "\n";
        Files.writeString(deps.resolve(DependencyManifest.FILE_NAME), manifest, StandardCharsets.UTF_8);
        stub = new StubInstrumentation();
        watcher = new DependencyJarWatcher(stub.proxy(), deps, 50L);

        watcher.start();

        assertEquals(List.of("a.jar", "b.JAR"), stub.appendedNames(),
                "应只追加清单中真实存在的合法 jar，注释/空行/坏行/缺失 jar 忽略");
        assertEquals(2, stub.attemptCount());
        assertTrue(watcher.appender().appendedJars().contains(DepsTestSupport.normalized(a)));
        assertTrue(watcher.appender().appendedJars().contains(DepsTestSupport.normalized(b)));
    }

    @Test
    void manifestCreatedAndModifiedWhileRunningAppendsOnlyNewJars() throws Exception {
        Path deps = Files.createDirectories(tempDir.resolve("deps"));
        Path libs = Files.createDirectories(tempDir.resolve("libs"));
        Path a = DepsTestSupport.writeJar(libs.resolve("a.jar"), "a");
        Path b = DepsTestSupport.writeJar(libs.resolve("b.jar"), "b");
        stub = new StubInstrumentation();
        List<AppendResult> results = Collections.synchronizedList(new ArrayList<>());
        watcher = new DependencyJarWatcher(stub.proxy(), deps, 50L, results::add);
        watcher.start();
        assertTrue(stub.appendedNames().isEmpty(), "空目录且无清单时不应追加");

        Path manifest = deps.resolve(DependencyManifest.FILE_NAME);
        Files.writeString(manifest, DependencyManifest.HEADER + "\n" + a.toAbsolutePath() + "\n",
                StandardCharsets.UTF_8);
        DepsTestSupport.waitUntil(() -> stub.appendedNames().contains("a.jar"), 5000L,
                "新建清单引用的 jar 应被追加: " + stub.appendedNames() + " / " + results);

        Files.writeString(manifest, DependencyManifest.HEADER + "\n"
                + a.toAbsolutePath() + "\n" + b.toAbsolutePath() + "\n", StandardCharsets.UTF_8);
        DepsTestSupport.waitUntil(() -> stub.appendedNames().contains("b.jar"), 5000L,
                "修改清单新增的 jar 应被追加: " + stub.appendedNames() + " / " + results);

        assertEquals(List.of("a.jar", "b.jar"), stub.appendedNames());
        assertEquals(2, stub.attemptCount(), "清单中已追加过的 jar 不应重复调用 appendToSystemClassLoaderSearch");
    }

    @Test
    void atomicManifestReplaceWhileRunningAppendsNewJar() throws Exception {
        Path deps = Files.createDirectories(tempDir.resolve("deps"));
        Path libs = Files.createDirectories(tempDir.resolve("libs"));
        Path manifest = deps.resolve(DependencyManifest.FILE_NAME);
        Files.writeString(manifest, "# initial\n", StandardCharsets.UTF_8);
        stub = new StubInstrumentation();
        watcher = new DependencyJarWatcher(stub.proxy(), deps, 50L);
        watcher.start();
        assertTrue(stub.appendedNames().isEmpty());

        Path c = DepsTestSupport.writeJar(libs.resolve("c.jar"), "c");
        Path temp = deps.resolve("hotreload-deps.tmp");
        Files.writeString(temp, c.toAbsolutePath() + "\n", StandardCharsets.UTF_8);
        Files.move(temp, manifest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);

        DepsTestSupport.waitUntil(() -> stub.appendedNames().contains("c.jar"), 5000L,
                "原子替换清单后新增 jar 应被追加: " + stub.appendedNames());
        assertEquals(List.of("c.jar"), stub.appendedNames());
    }

    @Test
    void manifestEntrySkippedWhenMissingIsAppendedAfterManifestUpdate() throws Exception {
        Path deps = Files.createDirectories(tempDir.resolve("deps"));
        Path libs = Files.createDirectories(tempDir.resolve("libs"));
        Path late = libs.resolve("late.jar");
        Path manifest = deps.resolve(DependencyManifest.FILE_NAME);
        Files.writeString(manifest, late.toAbsolutePath() + "\n", StandardCharsets.UTF_8);
        stub = new StubInstrumentation();
        watcher = new DependencyJarWatcher(stub.proxy(), deps, 50L);
        watcher.start();
        assertTrue(stub.appendedNames().isEmpty(), "清单中尚不存在的 jar 应被忽略");

        DepsTestSupport.writeJar(late, "late");
        Files.writeString(manifest, late.toAbsolutePath() + "\n# touched\n", StandardCharsets.UTF_8);

        DepsTestSupport.waitUntil(() -> stub.appendedNames().contains("late.jar"), 5000L,
                "jar 补齐后修改清单应触发追加: " + stub.appendedNames());
        assertEquals(List.of("late.jar"), stub.appendedNames());
    }

    @Test
    void badOrMissingManifestDoesNotBreakJarWatching() throws Exception {
        Path deps = Files.createDirectories(tempDir.resolve("deps"));
        Path manifest = deps.resolve(DependencyManifest.FILE_NAME);
        Files.writeString(manifest, "not a path\nrelative.jar\n\n# comment\n", StandardCharsets.UTF_8);
        stub = new StubInstrumentation();
        watcher = new DependencyJarWatcher(stub.proxy(), deps, 50L);
        watcher.start();
        assertTrue(stub.appendedNames().isEmpty(), "坏行清单不应追加任何 jar");

        Files.writeString(manifest, "# only comment\n", StandardCharsets.UTF_8);
        DepsTestSupport.writeJar(deps.resolve("real.jar"), "real");

        DepsTestSupport.waitUntil(() -> stub.appendedNames().contains("real.jar"), 5000L,
                "清单修改/坏行不影响目录内 .jar 监听: " + stub.appendedNames());
        assertEquals(List.of("real.jar"), stub.appendedNames());
    }
}
