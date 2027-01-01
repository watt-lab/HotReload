package lab.watt.hotreload.core.redefine;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 测试辅助：运行时用 {@code javax.tools.JavaCompiler} 编译 v1/v2 两版源码，
 * 用 {@link URLClassLoader} 从 v1 输出目录加载类，把 v2 字节码写入临时 watch 根目录，
 * 结束时清理临时目录。无需真实 JBR / Instrumentation。
 */
public final class TestClassCompiler implements AutoCloseable {

    private final Path baseDir;
    private final Path v1Dir;
    private final Path watchRoot;
    private final URLClassLoader loader;
    private int compileCounter;

    public TestClassCompiler(Path baseDir) throws IOException {
        this.baseDir = baseDir.toAbsolutePath();
        this.v1Dir = this.baseDir.resolve("v1-classes");
        this.watchRoot = this.baseDir.resolve("watch");
        Files.createDirectories(v1Dir);
        Files.createDirectories(watchRoot);
        this.loader = new URLClassLoader(new URL[]{v1Dir.toUri().toURL()},
                TestClassCompiler.class.getClassLoader());
    }

    public Path watchRoot() {
        return watchRoot;
    }

    /**
     * v1 类输出目录的 URL：供测试用第二个 ClassLoader 加载同名类（多 ClassLoader 场景）。
     */
    public URL v1ClassesUrl() {
        try {
            return v1Dir.toUri().toURL();
        } catch (Exception e) {
            throw new IllegalStateException("cannot build v1 classes url", e);
        }
    }

    /**
     * 编译 v1 版本源码到类加载目录。
     */
    public void compileV1(String className, String source) throws IOException {
        compile(className, source, v1Dir);
    }

    /**
     * 从 v1 类加载器加载类。
     */
    public Class<?> loadV1(String className) throws ClassNotFoundException {
        return loader.loadClass(className);
    }

    /**
     * 把 v1 字节码复制到 watch 根目录（用于首次刷新建立基线）。
     */
    public void publishV1(String className) throws IOException {
        copyClassFiles(v1Dir, watchRoot);
    }

    /**
     * 编译 v2 版本源码，并把产出的全部 .class 文件写入 watch 根目录。
     */
    public void publishV2(String className, String source) throws IOException {
        Path v2Dir = baseDir.resolve("v2-" + (compileCounter + 1));
        compile(className, source, v2Dir);
        copyClassFiles(v2Dir, watchRoot);
    }

    private void compile(String className, String source, Path outputDir) throws IOException {
        compileCounter++;
        Path sourceRoot = baseDir.resolve("src-" + compileCounter);
        Path sourceFile = sourceRoot.resolve(className.replace('.', '/') + ".java");
        Files.createDirectories(sourceFile.getParent());
        Files.writeString(sourceFile, source, StandardCharsets.UTF_8);
        Files.createDirectories(outputDir);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("JDK JavaCompiler is unavailable");
        }
        String classpath = System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path"));
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager =
                     compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjects(sourceFile.toFile());
            List<String> options = List.of(
                    "-d", outputDir.toString(),
                    "-classpath", classpath,
                    "-encoding", "UTF-8");
            Boolean ok = compiler.getTask(null, fileManager, diagnostics, options, null, units).call();
            if (!Boolean.TRUE.equals(ok)) {
                String messages = diagnostics.getDiagnostics().stream()
                        .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                        .map(Diagnostic::toString)
                        .collect(Collectors.joining(System.lineSeparator()));
                throw new IllegalStateException("compilation failed for " + className + ":" + System.lineSeparator()
                        + messages);
            }
        }
    }

    private static void copyClassFiles(Path fromDir, Path toDir) throws IOException {
        if (!Files.isDirectory(fromDir)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(fromDir)) {
            for (Path file : stream.filter(Files::isRegularFile).collect(Collectors.toList())) {
                if (!file.getFileName().toString().endsWith(".class")) {
                    continue;
                }
                Path target = toDir.resolve(fromDir.relativize(file));
                Files.createDirectories(target.getParent());
                Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    @Override
    public void close() throws IOException {
        try {
            loader.close();
        } catch (IOException ignored) {
            // ignore
        }
        if (Files.exists(baseDir)) {
            try (Stream<Path> stream = Files.walk(baseDir)) {
                for (Path path : stream.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }
}
