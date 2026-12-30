package lab.watt.hotreload.dev;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * hotreload-dev：命令行开发启动器。
 *
 * <p>监听源码 / 资源目录，保存即 javac 增量编译（或资源同步）到输出目录，并以 -javaagent 启动应用；
 * 运行中的 HotReload agent 检测到输出目录变化后完成热替换，全程不重启 JVM。</p>
 */
public final class HotReloadDev {

    private static final long DEBOUNCE_MILLIS = 250L;

    private static Path outDir;
    private static String classpath;
    private static final List<Path> sourceRoots = new ArrayList<>();
    private static final List<Path> resourceRoots = new ArrayList<>();

    private HotReloadDev() {
    }

    public static void main(String[] args) throws Exception {
        String mainClass = null;
        String cp = null;
        String out = null;
        String agent = null;
        String javaExe = null;
        List<Path> sources = new ArrayList<>();
        List<Path> resources = new ArrayList<>();
        List<String> jvmArgs = new ArrayList<>();
        List<String> appArgs = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--".equals(arg)) {
                appArgs.addAll(Arrays.asList(args).subList(i + 1, args.length));
                break;
            }
            switch (arg) {
                case "--main" -> mainClass = next(args, ++i);
                case "--cp", "--classpath" -> cp = next(args, ++i);
                case "--out" -> out = next(args, ++i);
                case "--source", "--sources" -> addPaths(sources, next(args, ++i));
                case "--resource", "--resources" -> addPaths(resources, next(args, ++i));
                case "--agent" -> agent = next(args, ++i);
                case "--java" -> javaExe = next(args, ++i);
                case "--jvm-arg" -> jvmArgs.add(next(args, ++i));
                case "-h", "--help" -> {
                    printUsage();
                    return;
                }
                default -> {
                    System.err.println("[hotreload-dev] unknown option: " + arg);
                    printUsage();
                    System.exit(1);
                }
            }
        }

        if (mainClass == null || cp == null || out == null) {
            System.err.println("[hotreload-dev] --main, --cp and --out are required");
            printUsage();
            System.exit(1);
        }
        Path outPath = Path.of(out).toAbsolutePath().normalize();
        Files.createDirectories(outPath);
        outDir = outPath;
        classpath = cp;
        for (Path path : sources) {
            Path normalized = path.toAbsolutePath().normalize();
            if (Files.isDirectory(normalized)) {
                sourceRoots.add(normalized);
            } else {
                System.err.println("[hotreload-dev] source dir not found, ignored: " + normalized);
            }
        }
        for (Path path : resources) {
            Path normalized = path.toAbsolutePath().normalize();
            if (Files.isDirectory(normalized)) {
                resourceRoots.add(normalized);
            } else {
                System.err.println("[hotreload-dev] resource dir not found, ignored: " + normalized);
            }
        }

        Path agentJar = agent != null ? Path.of(agent).toAbsolutePath().normalize() : findDefaultAgent();
        if (agentJar == null || !Files.isRegularFile(agentJar)) {
            System.err.println("[hotreload-dev] agent jar not found, pass --agent <hotreload-agent.jar>"
                    + " or set HOTRELOAD_AGENT");
            System.exit(1);
        }
        Path javaPath = javaExe != null ? Path.of(javaExe)
                : Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java");

        System.out.println("[hotreload-dev] agent: " + agentJar);
        System.out.println("[hotreload-dev] java: " + javaPath);
        System.out.println("[hotreload-dev] out: " + outDir);
        System.out.println("[hotreload-dev] sources: " + sourceRoots);
        System.out.println("[hotreload-dev] resources: " + resourceRoots);

        List<String> command = new ArrayList<>();
        command.add(javaPath.toString());
        command.addAll(jvmArgs);
        command.add("-javaagent:" + agentJar);
        String childCp = classpath;
        if (!childCp.contains(outDir.toString())) {
            childCp = outDir + File.pathSeparator + childCp;
        }
        command.add("-cp");
        command.add(childCp);
        command.add(mainClass);
        command.addAll(appArgs);
        ProcessBuilder processBuilder = new ProcessBuilder(command).inheritIO();
        Process child = processBuilder.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (child.isAlive()) {
                child.destroy();
            }
        }));
        System.out.println("[hotreload-dev] app started (pid " + child.pid() + "): " + mainClass);

        try (WatchService watchService = FileSystems.getDefault().newWatchService()) {
            Map<WatchKey, Path> keys = new LinkedHashMap<>();
            for (Path root : sourceRoots) {
                registerRecursively(root, watchService, keys);
            }
            for (Path root : resourceRoots) {
                registerRecursively(root, watchService, keys);
            }
            Set<Path> pending = new LinkedHashSet<>();
            long lastEventAt = 0L;
            while (child.isAlive()) {
                WatchKey key = watchService.poll(50, TimeUnit.MILLISECONDS);
                while (key != null) {
                    Path dir = keys.get(key);
                    if (dir != null) {
                        for (WatchEvent<?> event : key.pollEvents()) {
                            if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                                continue;
                            }
                            Object context = event.context();
                            if (!(context instanceof Path name)) {
                                continue;
                            }
                            Path childPath = dir.resolve(name);
                            if (event.kind() == StandardWatchEventKinds.ENTRY_CREATE && Files.isDirectory(childPath)) {
                                registerRecursively(childPath, watchService, keys);
                                continue;
                            }
                            if (Files.isDirectory(childPath)) {
                                continue;
                            }
                            pending.add(childPath);
                            lastEventAt = System.currentTimeMillis();
                        }
                    }
                    if (!key.reset()) {
                        keys.remove(key);
                    }
                    key = watchService.poll();
                }
                if (!pending.isEmpty() && System.currentTimeMillis() - lastEventAt >= DEBOUNCE_MILLIS) {
                    Set<Path> batch = new LinkedHashSet<>(pending);
                    pending.clear();
                    for (Path changed : batch) {
                        handleChange(changed);
                    }
                }
            }
            System.out.println("[hotreload-dev] app exited with code " + child.exitValue());
        }
    }

    private static void handleChange(Path changed) {
        Path absolute = changed.toAbsolutePath().normalize();
        if (!Files.isRegularFile(absolute)) {
            System.out.println("[hotreload-dev] removed (JVM 无法卸载类，重启才能消失): " + absolute);
            return;
        }
        if (absolute.getFileName().toString().endsWith(".java")) {
            Path root = owningRoot(absolute, sourceRoots);
            if (root != null) {
                compile(absolute, root);
                return;
            }
        }
        Path resourceRoot = owningRoot(absolute, resourceRoots);
        if (resourceRoot != null) {
            copyResource(absolute, resourceRoot);
        }
    }

    private static void compile(Path javaFile, Path sourceRoot) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            System.err.println("[hotreload-dev] 当前运行时没有 javac（需要 JDK 启动 hotreload-dev）");
            return;
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager =
                     compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjects(javaFile.toFile());
            List<String> options = new ArrayList<>();
            options.add("-encoding");
            options.add("UTF-8");
            options.add("-d");
            options.add(outDir.toString());
            options.add("-classpath");
            options.add(outDir + File.pathSeparator + classpath);
            JavaCompiler.CompilationTask task =
                    compiler.getTask(null, fileManager, diagnostics, options, null, units);
            boolean ok = Boolean.TRUE.equals(task.call());
            Path relative = sourceRoot.relativize(javaFile);
            for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
                if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                    System.err.println("[hotreload-dev] compile error: " + diagnostic.getMessage(null));
                }
            }
            if (ok) {
                System.out.println("[hotreload-dev] compiled: " + relative);
            } else {
                System.err.println("[hotreload-dev] compile failed (old class kept): " + relative);
            }
        } catch (Throwable t) {
            System.err.println("[hotreload-dev] compile error for " + javaFile + ": " + t);
        }
    }

    private static void copyResource(Path source, Path resourceRoot) {
        try {
            Path relative = resourceRoot.relativize(source);
            Path target = outDir.resolve(relative);
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
            System.out.println("[hotreload-dev] resource synced: " + relative);
        } catch (Throwable t) {
            System.err.println("[hotreload-dev] resource sync failed for " + source + ": " + t);
        }
    }

    private static Path owningRoot(Path file, List<Path> roots) {
        Path best = null;
        for (Path root : roots) {
            if (file.startsWith(root) && (best == null || root.getNameCount() > best.getNameCount())) {
                best = root;
            }
        }
        return best;
    }

    private static void registerRecursively(Path dir, WatchService watchService, Map<WatchKey, Path> keys) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try {
            WatchKey key = dir.register(watchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE);
            keys.put(key, dir);
        } catch (IOException e) {
            System.err.println("[hotreload-dev] cannot watch " + dir + ": " + e);
            return;
        }
        try (DirectoryStream<Path> children = Files.newDirectoryStream(dir)) {
            for (Path child : children) {
                if (Files.isDirectory(child)) {
                    registerRecursively(child, watchService, keys);
                }
            }
        } catch (IOException e) {
            System.err.println("[hotreload-dev] cannot scan " + dir + ": " + e);
        }
    }

    private static Path findDefaultAgent() {
        String env = System.getenv("HOTRELOAD_AGENT");
        if (env != null && !env.isBlank()) {
            Path path = Path.of(env).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        for (String candidate : new String[]{
                "hotreload-agent.jar",
                "hotreload-agent/target/hotreload-agent.jar"}) {
            Path path = Paths.get(candidate).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        return null;
    }

    private static void addPaths(List<Path> target, String raw) {
        if (raw == null) {
            return;
        }
        for (String part : raw.split("[,;]")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                target.add(Paths.get(trimmed));
            }
        }
    }

    private static String next(String[] args, int index) {
        if (index >= args.length) {
            System.err.println("[hotreload-dev] missing value for " + args[index - 1]);
            System.exit(1);
        }
        return args[index];
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static void printUsage() {
        System.out.println("""
                Usage: hotreload-dev --main <MainClass> --cp <classpath> --out <outputDir>
                                     [--sources <dir1,dir2>] [--resources <dir1,dir2>]
                                     [--agent <hotreload-agent.jar>] [--java <java>] [--jvm-arg <arg>]...
                                     [-- <application args>]

                监听源码 / 资源目录，保存即编译或同步到输出目录，并由运行中的 agent 完成热重载。""");
    }
}