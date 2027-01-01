package lab.watt.hotreload.core.restart;

import lab.watt.hotreload.core.HotReloadConfig;
import lab.watt.hotreload.core.redefine.RedefinitionResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * {@link RestartManager} 测试：requiresRestart 判定、sun.java.command 解析、重启编排
 * （假 main 类 + 注入的 context closer / parent loader，不依赖真实 Spring 与 Instrumentation）、
 * 防重入、失败隔离、连续重启次数限制与配置开关。
 */
class RestartManagerTest {

    private static final String FAKE_MAIN = "smoke.FakeApp";

    @TempDir
    Path tempDir;

    private String previousJavaCommand;

    @BeforeEach
    void saveJavaCommand() {
        previousJavaCommand = System.getProperty("sun.java.command");
    }

    @AfterEach
    void restoreJavaCommand() {
        if (previousJavaCommand == null) {
            System.clearProperty("sun.java.command");
        } else {
            System.setProperty("sun.java.command", previousJavaCommand);
        }
    }

    // ------------------------------------------------------------------
    // requiresRestart 判定
    // ------------------------------------------------------------------

    @Test
    void requiresRestartMatchesRestartHintsOnlyWhenFailed() {
        String restartHint = "foo.Bar: 修改父类/接口被 JVM 拒绝：JBR 增强模式支持接口增删与首次修改父类，"
                + "再次修改父类或标准 JDK 下需要重启应用";
        String jbrHint = "foo.Bar: 增删方法/字段等结构改动需要 JetBrains Runtime 并开启 "
                + "-XX:+AllowEnhancedClassRedefinition（IDEA 插件检测到 JBR 会自动加上）";
        String notModifiableHint = "foo.Bar: 该类不可重定义（可能是 JDK 内部类或已固定），无法热替换";
        String driftHint = "foo.Bar: 旧匿名内部类已删除或无法匹配旧结构，已跳过重定义，如行为异常请重启应用";
        String retryHint = "foo.Bar: 类定义不匹配或类被重新加载，请重试或重启";
        String genericHint = "foo.Bar: JVM 拒绝重定义，已保留旧类；详见控制台 [HotReload] 日志";

        assertTrue(RestartManager.requiresRestart(resultWithHint(restartHint)));
        assertTrue(RestartManager.requiresRestart(resultWithHint(jbrHint)));
        assertTrue(RestartManager.requiresRestart(resultWithHint(notModifiableHint)));
        assertTrue(RestartManager.requiresRestart(resultWithHint(driftHint)));
        assertTrue(RestartManager.requiresRestart(resultWithHint(retryHint)));
        // 未命中重启类文案
        assertFalse(RestartManager.requiresRestart(resultWithHint(genericHint)));
        // failed 为空即使 hint 命中也不触发
        assertFalse(RestartManager.requiresRestart(new RedefinitionResult(
                List.of(), List.of(), List.of(), List.of(restartHint))));
        // hints 为空不触发
        assertFalse(RestartManager.requiresRestart(new RedefinitionResult(
                List.of(), List.of(), List.of("foo.Bar: failed"), List.of())));
        assertFalse(RestartManager.requiresRestart(null));
    }

    private static RedefinitionResult resultWithHint(String hint) {
        return new RedefinitionResult(List.of(), List.of(), List.of("foo.Bar: failed"), List.of(hint));
    }

    // ------------------------------------------------------------------
    // sun.java.command 解析
    // ------------------------------------------------------------------

    @Test
    void parsesStandardJavaCommandWithArguments() {
        RestartManager.MainCommand command = RestartManager.parseJavaCommand("com.example.Main");
        assertNotNull(command);
        assertEquals("com.example.Main", command.mainClass());
        assertTrue(command.args().isEmpty());

        RestartManager.MainCommand withArgs = RestartManager.parseJavaCommand(
                "  com.example.Main --server.port=8080 --name=dev extra ");
        assertNotNull(withArgs);
        assertEquals("com.example.Main", withArgs.mainClass());
        assertEquals(List.of("--server.port=8080", "--name=dev", "extra"), withArgs.args());
    }

    @Test
    void parsesJarLaunchCommandsWithArguments() {
        // 相对路径 jar：首 token 即 jar 路径
        RestartManager.MainCommand relative = RestartManager.parseJavaCommand("app.jar --x 1");
        assertNotNull(relative);
        assertTrue(relative.isJarLaunch());
        assertNull(relative.mainClass());
        assertEquals(Path.of("app.jar").toAbsolutePath().normalize(), relative.jarPath());
        assertEquals(List.of("--x", "1"), relative.args());

        // 绝对路径 jar + 参数
        Path jar = tempDir.resolve("nested/demo-app.jar").toAbsolutePath().normalize();
        RestartManager.MainCommand absolute = RestartManager.parseJavaCommand(
                jar + " --server.port=8080 extra");
        assertNotNull(absolute);
        assertTrue(absolute.isJarLaunch());
        assertNull(absolute.mainClass());
        assertEquals(jar, absolute.jarPath());
        assertEquals(List.of("--server.port=8080", "extra"), absolute.args());

        // 带 "-jar" 前缀的字符串（防御性兼容）
        RestartManager.MainCommand prefixed = RestartManager.parseJavaCommand("-jar " + jar + " --flag value");
        assertNotNull(prefixed);
        assertTrue(prefixed.isJarLaunch());
        assertEquals(jar, prefixed.jarPath());
        assertEquals(List.of("--flag", "value"), prefixed.args());

        // 目录形式路径与无参数
        RestartManager.MainCommand noArgs = RestartManager.parseJavaCommand("path/to/app.JAR");
        assertNotNull(noArgs);
        assertTrue(noArgs.isJarLaunch());
        assertEquals(Path.of("path/to/app.JAR").toAbsolutePath().normalize(), noArgs.jarPath());
        assertTrue(noArgs.args().isEmpty());
    }

    @Test
    void rejectsUnsupportedLaunchCommands() {
        assertNull(RestartManager.parseJavaCommand(null));
        assertNull(RestartManager.parseJavaCommand("   "));
        assertNull(RestartManager.parseJavaCommand("-jar"));
        assertNull(RestartManager.parseJavaCommand("-jar -x"));
        assertNull(RestartManager.parseJavaCommand("-cp lib/app.jar com.example.Main"));
        assertNull(RestartManager.parseJavaCommand("-m app"));
        assertNull(RestartManager.parseJavaCommand("path/to/plain-name"));
        assertNull(RestartManager.parseJavaCommand("@argfile-not-exists"));
    }

    @Test
    void parsesModuleLaunchCommands() {
        RestartManager.MainCommand command = RestartManager.parseJavaCommand(
                "-m app/com.example.Main --server.port=8080 value");
        assertNotNull(command);
        assertEquals("com.example.Main", command.mainClass());
        assertEquals(List.of("--server.port=8080", "value"), command.args());

        RestartManager.MainCommand longForm = RestartManager.parseJavaCommand(
                "--module my.module/com.example.Main");
        assertNotNull(longForm);
        assertEquals("com.example.Main", longForm.mainClass());
        assertTrue(longForm.args().isEmpty());

        RestartManager.MainCommand bare = RestartManager.parseJavaCommand("app/com.example.Main --x");
        assertNotNull(bare);
        assertEquals("com.example.Main", bare.mainClass());
        assertEquals(List.of("--x"), bare.args());
    }

    @Test
    void parsesArgfileLaunchCommands() throws Exception {
        Path argfile = tempDir.resolve("app.args");
        Files.writeString(argfile, """
                # comment line
                com.example.Main --name "hello world" 'single value' --flag
                """);
        RestartManager.MainCommand command = RestartManager.parseJavaCommand("@" + argfile);
        assertNotNull(command);
        assertEquals("com.example.Main", command.mainClass());
        assertEquals(List.of("--name", "hello world", "single value", "--flag"), command.args());

        Path jarArgfile = tempDir.resolve("jar.args");
        Files.writeString(jarArgfile, "-jar app.jar --flag\n");
        RestartManager.MainCommand jarCommand = RestartManager.parseJavaCommand("@" + jarArgfile);
        assertNotNull(jarCommand);
        assertTrue(jarCommand.isJarLaunch());
        assertEquals(List.of("--flag"), jarCommand.args());
    }

    // ------------------------------------------------------------------
    // 重启编排
    // ------------------------------------------------------------------

    @Test
    void restartClosesContextsAndRunsMainInRestartClassLoader() throws Exception {
        Path watchRoot = compileFakeApp("basic");
        Path marker = tempDir.resolve("basic-marker.txt");
        System.setProperty("sun.java.command", FAKE_MAIN + " " + marker + " alpha beta");
        AtomicInteger closes = new AtomicInteger();

        RestartManager manager = new RestartManager(List.of(watchRoot), true,
                closes::incrementAndGet, getClass().getClassLoader(), 3, 0L);

        assertTrue(manager.restart());
        String content = awaitMarker(marker);
        assertEquals(1, closes.get());
        assertEquals(1, manager.totalRestarts());
        assertNotNull(manager.currentLoader());
        assertTrue(content.contains("args=" + marker + ",alpha,beta"), content);
        assertTrue(content.contains("mainLoader=" + RestartClassLoader.class.getName()), content);
        assertTrue(content.contains("tccl=" + RestartClassLoader.class.getName()), content);
        assertTrue(content.contains("thread=hotreload-restart-main"), content);
    }

    @Test
    void contextCloserFailureIsIsolatedAndDoesNotBlockRestart() throws Exception {
        Path watchRoot = compileFakeApp("closer-fail");
        Path marker = tempDir.resolve("closer-fail-marker.txt");
        System.setProperty("sun.java.command", FAKE_MAIN + " " + marker);
        AtomicInteger closes = new AtomicInteger();
        Runnable closer = () -> {
            closes.incrementAndGet();
            throw new IllegalStateException("closer boom (fake)");
        };

        RestartManager manager = new RestartManager(List.of(watchRoot), true,
                closer, getClass().getClassLoader(), 3, 0L);

        assertTrue(manager.restart());
        String content = awaitMarker(marker);
        assertEquals(1, closes.get());
        assertTrue(content.contains("mainLoader=" + RestartClassLoader.class.getName()), content);
    }

    @Test
    void missingMainClassFailureIsIsolatedAndDoesNotThrow() {
        Path watchRoot = createWatchRoot("missing-main");
        System.setProperty("sun.java.command", "smoke.DoesNotExist --flag");
        RestartManager manager = new RestartManager(List.of(watchRoot), true,
                () -> { }, getClass().getClassLoader(), 3, 0L);

        assertTrue(manager.restart());
        assertEquals(1, manager.totalRestarts());
    }

    @Test
    void unsupportedLaunchCommandSkipsWithoutClosingContexts() {
        Path watchRoot = createWatchRoot("unsupported");
        System.setProperty("sun.java.command", "-cp lib/app.jar com.example.Main --x");
        AtomicInteger closes = new AtomicInteger();
        RestartManager manager = new RestartManager(List.of(watchRoot), true,
                closes::incrementAndGet, getClass().getClassLoader(), 3, 0L);

        assertFalse(manager.restart());
        assertEquals(0, closes.get());
        assertEquals(0, manager.totalRestarts());
    }

    @Test
    void restartSupportsModuleMainCommandSyntax() throws Exception {
        Path watchRoot = compileFakeApp("module-main");
        Path marker = tempDir.resolve("module-main-marker.txt");
        System.setProperty("sun.java.command", "-m app/" + FAKE_MAIN + " " + marker + " modArg");
        AtomicInteger closes = new AtomicInteger();
        RestartManager manager = new RestartManager(List.of(watchRoot), true,
                closes::incrementAndGet, getClass().getClassLoader(), 3, 0L);

        assertTrue(manager.restart());
        String content = awaitMarker(marker);
        assertEquals(1, closes.get());
        assertTrue(content.contains("args=" + marker + ",modArg"), content);
    }

    // ------------------------------------------------------------------
    // -jar 重启编排
    // ------------------------------------------------------------------

    @Test
    void restartFromJarLoadsManifestMainClassViaParentLoaderAndRunsMain() throws Exception {
        Path jar = buildJar("jar-basic", "smoke.JarApp", "smoke.JarApp", """
                package smoke;

                import java.nio.file.Files;
                import java.nio.file.Path;

                public class JarApp {
                    public static void main(String[] args) throws Exception {
                        String marker = args[0];
                        StringBuilder sb = new StringBuilder();
                        sb.append("args=").append(String.join(",", args)).append("\\n");
                        sb.append("mainLoader=").append(JarApp.class.getClassLoader().getClass().getName()).append("\\n");
                        sb.append("tccl=").append(Thread.currentThread().getContextClassLoader().getClass().getName()).append("\\n");
                        sb.append("thread=").append(Thread.currentThread().getName());
                        Files.writeString(Path.of(marker), sb.toString());
                    }
                }
                """);
        Path watchRoot = createWatchRoot("jar-basic");
        Path marker = tempDir.resolve("jar-basic-marker.txt");
        System.setProperty("sun.java.command", jar + " " + marker + " alpha beta");
        AtomicInteger closes = new AtomicInteger();

        try (URLClassLoader parent = new URLClassLoader(new URL[]{jar.toUri().toURL()},
                getClass().getClassLoader())) {
            RestartManager manager = new RestartManager(List.of(watchRoot), true,
                    closes::incrementAndGet, parent, 3, 0L);

            assertTrue(manager.restart());
            String content = awaitMarker(marker);
            assertEquals(1, closes.get());
            assertEquals(1, manager.totalRestarts());
            assertNotNull(manager.currentLoader());
            assertTrue(content.contains("args=" + marker + ",alpha,beta"), content);
            // jar 模式用 parentLoader（可加载 jar 的 URLClassLoader）加载 Main-Class
            assertTrue(content.contains("mainLoader=java.net.URLClassLoader"), content);
            // TCCL 为新 RestartClassLoader，线程名沿用 hotreload-restart-main
            assertTrue(content.contains("tccl=" + RestartClassLoader.class.getName()), content);
            assertTrue(content.contains("thread=hotreload-restart-main"), content);
        }
    }

    @Test
    void jarWithoutMainClassSkipsWithoutClosingContexts() throws Exception {
        Path jar = buildJar("jar-no-main", "smoke.JarNoMain", null, """
                package smoke;

                public class JarNoMain {
                    public static void main(String[] args) {
                    }
                }
                """);
        Path watchRoot = createWatchRoot("jar-no-main");
        System.setProperty("sun.java.command", jar + " --x");
        AtomicInteger closes = new AtomicInteger();
        RestartManager manager = new RestartManager(List.of(watchRoot), true,
                closes::incrementAndGet, getClass().getClassLoader(), 3, 0L);

        assertFalse(manager.restart());
        assertEquals(0, closes.get());
        assertEquals(0, manager.totalRestarts());
        assertNull(manager.currentLoader());
    }

    @Test
    void missingJarSkipsWithoutClosingContexts() {
        Path watchRoot = createWatchRoot("jar-missing");
        Path missing = tempDir.resolve("does-not-exist.jar");
        System.setProperty("sun.java.command", missing + " --x");
        AtomicInteger closes = new AtomicInteger();
        RestartManager manager = new RestartManager(List.of(watchRoot), true,
                closes::incrementAndGet, getClass().getClassLoader(), 3, 0L);

        assertFalse(manager.restart());
        assertEquals(0, closes.get());
        assertEquals(0, manager.totalRestarts());
        assertNull(manager.currentLoader());
    }

    @Test
    void corruptJarSkipsWithoutClosingContexts() throws Exception {
        Path watchRoot = createWatchRoot("jar-corrupt");
        Path corrupt = tempDir.resolve("corrupt.jar");
        Files.writeString(corrupt, "not a zip file");
        System.setProperty("sun.java.command", corrupt + " --x");
        AtomicInteger closes = new AtomicInteger();
        RestartManager manager = new RestartManager(List.of(watchRoot), true,
                closes::incrementAndGet, getClass().getClassLoader(), 3, 0L);

        assertFalse(manager.restart());
        assertEquals(0, closes.get());
        assertEquals(0, manager.totalRestarts());
    }

    @Test
    void reentrantRestartIsRejected() throws Exception {
        Path watchRoot = compileFakeApp("reentrant");
        Path marker = tempDir.resolve("reentrant-marker.txt");
        System.setProperty("sun.java.command", FAKE_MAIN + " " + marker);
        AtomicReference<RestartManager> holder = new AtomicReference<>();
        AtomicBoolean nestedResult = new AtomicBoolean(true);

        RestartManager manager = new RestartManager(List.of(watchRoot), true,
                () -> nestedResult.set(holder.get().restart()), getClass().getClassLoader(), 3, 0L);
        holder.set(manager);

        assertTrue(manager.restart());
        assertFalse(nestedResult.get(), "nested restart should be rejected while restarting");
        String content = awaitMarker(marker);
        assertTrue(content.contains("mainLoader=" + RestartClassLoader.class.getName()), content);
        assertEquals(1, manager.totalRestarts());
    }

    @Test
    void consecutiveRestartsAreLimited() throws Exception {
        Path watchRoot = compileFakeApp("limit");
        Path marker = tempDir.resolve("limit-marker.txt");
        System.setProperty("sun.java.command", FAKE_MAIN + " " + marker);
        RestartManager manager = new RestartManager(List.of(watchRoot), true,
                () -> { }, getClass().getClassLoader(), 2, 0L);

        assertTrue(manager.restart());
        assertTrue(manager.restart());
        assertFalse(manager.restart());
        assertEquals(2, manager.totalRestarts());
        awaitMarker(marker);
    }

    @Test
    void disabledManagerNeverRestarts() throws Exception {
        Path watchRoot = compileFakeApp("disabled");
        Path marker = tempDir.resolve("disabled-marker.txt");
        System.setProperty("sun.java.command", FAKE_MAIN + " " + marker);
        AtomicInteger closes = new AtomicInteger();
        RestartManager manager = new RestartManager(List.of(watchRoot), false,
                closes::incrementAndGet, getClass().getClassLoader(), 3, 0L);

        assertFalse(manager.restart());
        manager.onRestartRequired(resultWithHint("foo.Bar: 需要重启应用"));
        Thread.sleep(150L);
        assertEquals(0, closes.get());
        assertEquals(0, manager.totalRestarts());
        assertFalse(Files.exists(marker));
    }

    @Test
    void onRestartRequiredTriggersAsyncOnlyForRestartHints() throws Exception {
        Path watchRoot = compileFakeApp("async");
        Path marker = tempDir.resolve("async-marker.txt");
        System.setProperty("sun.java.command", FAKE_MAIN + " " + marker + " asyncArg");
        AtomicInteger closes = new AtomicInteger();
        RestartManager manager = new RestartManager(List.of(watchRoot), true,
                closes::incrementAndGet, getClass().getClassLoader(), 3, 0L);

        // 未命中重启类 hint：不触发
        manager.onRestartRequired(resultWithHint("foo.Bar: JVM 拒绝重定义，已保留旧类"));
        Thread.sleep(150L);
        assertEquals(0, closes.get());
        assertEquals(0, manager.totalRestarts());

        // 命中重启类 hint：异步触发
        manager.onRestartRequired(resultWithHint(
                "foo.Bar: 修改父类/接口被 JVM 拒绝：再次修改父类或标准 JDK 下需要重启应用"));
        String content = awaitMarker(marker);
        assertEquals(1, closes.get());
        assertEquals(1, manager.totalRestarts());
        assertTrue(content.contains("mainLoader=" + RestartClassLoader.class.getName()), content);
        assertTrue(content.contains("args=" + marker + ",asyncArg"), content);
    }

    // ------------------------------------------------------------------
    // 配置开关
    // ------------------------------------------------------------------

    @Test
    void fastRestartConfigDefaultsTrueAndCanBeDisabled() {
        String previous = System.getProperty("hotreload.fast-restart");
        try {
            System.clearProperty("hotreload.fast-restart");
            assertTrue(HotReloadConfig.load().fastRestart());
            System.setProperty("hotreload.fast-restart", "false");
            assertFalse(HotReloadConfig.load().fastRestart());
            System.setProperty("hotreload.fast-restart", "true");
            assertTrue(HotReloadConfig.load().fastRestart());
        } finally {
            if (previous == null) {
                System.clearProperty("hotreload.fast-restart");
            } else {
                System.setProperty("hotreload.fast-restart", previous);
            }
        }
    }

    // ------------------------------------------------------------------
    // 测试辅助
    // ------------------------------------------------------------------

    private Path createWatchRoot(String name) {
        try {
            return Files.createDirectories(tempDir.resolve("watch-" + name));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 编译指定类源码并打成带 MANIFEST.MF 的 jar；mainClass 为 null 时 manifest 不写 Main-Class。
     */
    private Path buildJar(String name, String className, String mainClass, String source) throws Exception {
        Path classesDir = tempDir.resolve("jar-classes-" + name);
        RestartTestCompiler.compile(tempDir.resolve("jar-src-" + name), classesDir, className, source);
        Path jar = tempDir.resolve("app-" + name + ".jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (mainClass != null) {
            manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, mainClass);
        }
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest);
             Stream<Path> walk = Files.walk(classesDir)) {
            List<Path> files = walk.filter(Files::isRegularFile).sorted().toList();
            for (Path file : files) {
                String entryName = classesDir.relativize(file).toString().replace('\\', '/');
                out.putNextEntry(new JarEntry(entryName));
                out.write(Files.readAllBytes(file));
                out.closeEntry();
            }
        }
        return jar;
    }

    private Path compileFakeApp(String name) throws Exception {
        Path watchRoot = createWatchRoot(name);
        RestartTestCompiler.compile(tempDir.resolve("src-" + name), watchRoot, FAKE_MAIN, """
                package smoke;

                import java.nio.file.Files;
                import java.nio.file.Path;

                public class FakeApp {
                    public static void main(String[] args) throws Exception {
                        String marker = args[0];
                        StringBuilder sb = new StringBuilder();
                        sb.append("args=").append(String.join(",", args)).append("\\n");
                        sb.append("mainLoader=").append(FakeApp.class.getClassLoader().getClass().getName()).append("\\n");
                        sb.append("tccl=").append(Thread.currentThread().getContextClassLoader().getClass().getName()).append("\\n");
                        sb.append("thread=").append(Thread.currentThread().getName());
                        Files.writeString(Path.of(marker), sb.toString());
                    }
                }
                """);
        return watchRoot;
    }

    private static String awaitMarker(Path marker) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            if (Files.isRegularFile(marker)) {
                String content = Files.readString(marker);
                if (!content.isEmpty()) {
                    return content;
                }
            }
            Thread.sleep(20L);
        }
        fail("timed out waiting for fake main marker: " + marker);
        return "";
    }
}
