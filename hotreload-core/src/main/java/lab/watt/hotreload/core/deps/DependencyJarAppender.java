package lab.watt.hotreload.core.deps;

import lab.watt.hotreload.core.HotReloadLog;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.jar.JarFile;

/**
 * 把新增依赖 jar 追加到 system class loader 搜索路径：调用
 * {@link Instrumentation#appendToSystemClassLoaderSearch(JarFile)} 后，应用后续的
 * {@code Class.forName}/资源查找即可从新 jar 中找到新类（已加载的类仍需走现有 redefineClasses 热替换）。
 *
 * <p>行为约定：
 * <ul>
 *   <li>只处理普通文件且文件名以 {@code .jar}（大小写不敏感）结尾；不存在、目录、非 jar 一律跳过；</li>
 *   <li>同一规范化路径（解析符号链接后的绝对路径）只追加一次，重复传入计入 {@code duplicates}；</li>
 *   <li>jar 通过 {@code new JarFile(file)} 打开，要求是合法 zip：损坏/半成品会打开失败并计入 {@code failed}
 *       （不记入已追加集合，后续调用可重试）；</li>
 *   <li>追加成功后 JarFile 保持打开（由 JVM 用于后续类加载），失败时立即关闭避免句柄泄漏；</li>
 *   <li>抛出 {@link UnsupportedOperationException}（自定义/非标准 system class loader，如 Spring Boot fat-jar 的
 *       LaunchedClassLoader）的 jar 记入 {@code unsupported}，后续调用不再重复尝试、不再重复告警；</li>
 *   <li>{@code instrumentation} 为 {@code null} 时告警并返回空结果；{@code jarPaths} 为 {@code null}/空安全返回；
 *       集合中的 {@code null} 元素忽略；单个 jar 的异常（含 {@link SecurityException}、{@link LinkageError} 等）
 *       逐文件隔离，不影响同批次其它 jar。</li>
 * </ul>
 *
 * <p>实例内部保存已追加/不支持的集合，可在多次调用间复用；并发调用通过内部锁串行化。
 */
public final class DependencyJarAppender {

    private static final String JAR_SUFFIX = ".jar";

    /**
     * 单次追加的结果快照，路径均为规范化后的绝对路径。
     *
     * @param appended    本次成功追加的 jar
     * @param duplicates  此前已追加过、本次跳过的 jar
     * @param skipped     不存在/目录/非 jar 的输入（null 元素直接忽略，不计入任何列表）
     * @param unsupported system class loader 不支持追加（{@link UnsupportedOperationException}）的 jar
     * @param failed      打开 jar 或追加失败（可重试）的 jar
     */
    public record AppendResult(List<Path> appended,
                               List<Path> duplicates,
                               List<Path> skipped,
                               List<Path> unsupported,
                               List<Path> failed) {

        public AppendResult {
            appended = List.copyOf(appended);
            duplicates = List.copyOf(duplicates);
            skipped = List.copyOf(skipped);
            unsupported = List.copyOf(unsupported);
            failed = List.copyOf(failed);
        }

        static AppendResult empty() {
            return new AppendResult(List.of(), List.of(), List.of(), List.of(), List.of());
        }

        /**
         * 本次是否有成功追加的 jar。
         */
        public boolean appendedAny() {
            return !appended.isEmpty();
        }

        /**
         * 是否存在可重试的失败（不含 system class loader 不支持的 jar）。
         */
        public boolean hasRetryableFailures() {
            return !failed.isEmpty();
        }
    }

    private final Object lock = new Object();
    private final Set<Path> appendedJars = new LinkedHashSet<>();
    private final Set<Path> unsupportedJars = new LinkedHashSet<>();

    /**
     * 追加一批候选依赖 jar；空输入或 {@code instrumentation} 为 null 时安全返回空结果。
     *
     * @param instrumentation agent 拿到的 Instrumentation；为 null 时告警并返回空结果
     * @param jarPaths        候选 jar 路径，允许包含不存在/非 jar/null 元素，均按跳过或忽略处理
     * @return 本次追加的分类结果
     */
    public AppendResult append(Instrumentation instrumentation, Collection<Path> jarPaths) {
        if (jarPaths == null || jarPaths.isEmpty()) {
            return AppendResult.empty();
        }
        if (instrumentation == null) {
            HotReloadLog.warn("cannot append dependency jars: instrumentation is null, "
                    + jarPaths.size() + " candidate(s) ignored");
            return AppendResult.empty();
        }
        List<Path> appended = new ArrayList<>();
        List<Path> duplicates = new ArrayList<>();
        List<Path> skipped = new ArrayList<>();
        List<Path> unsupported = new ArrayList<>();
        List<Path> failed = new ArrayList<>();
        synchronized (lock) {
            for (Path raw : jarPaths) {
                try {
                    appendSingle(instrumentation, raw, appended, duplicates, skipped, unsupported, failed);
                } catch (RuntimeException | LinkageError e) {
                    HotReloadLog.warn("unexpected error appending dependency jar " + raw + ": " + e, e);
                    if (raw != null) {
                        failed.add(raw);
                    }
                }
            }
        }
        return new AppendResult(appended, duplicates, skipped, unsupported, failed);
    }

    /**
     * 追加单个依赖 jar 的便捷重载。
     */
    public AppendResult append(Instrumentation instrumentation, Path jarPath) {
        return append(instrumentation, jarPath == null ? List.of() : List.of(jarPath));
    }

    /**
     * 当前已成功追加的 jar 路径（规范化绝对路径）只读副本，按追加顺序排列。
     */
    public Set<Path> appendedJars() {
        synchronized (lock) {
            return Collections.unmodifiableSet(new LinkedHashSet<>(appendedJars));
        }
    }

    private void appendSingle(Instrumentation instrumentation,
                              Path raw,
                              List<Path> appended,
                              List<Path> duplicates,
                              List<Path> skipped,
                              List<Path> unsupported,
                              List<Path> failed) {
        if (raw == null) {
            HotReloadLog.debug("ignore null dependency jar path");
            return;
        }
        Path normalized = normalize(raw);
        if (!isJarFile(normalized)) {
            HotReloadLog.debug("skip missing/non-jar dependency path: " + normalized);
            skipped.add(normalized);
            return;
        }
        if (unsupportedJars.contains(normalized)) {
            HotReloadLog.debug("skip previously unsupported dependency jar: " + normalized);
            unsupported.add(normalized);
            return;
        }
        if (appendedJars.contains(normalized)) {
            HotReloadLog.debug("dependency jar already appended: " + normalized);
            duplicates.add(normalized);
            return;
        }
        JarFile jarFile = null;
        try {
            jarFile = new JarFile(normalized.toFile());
            instrumentation.appendToSystemClassLoaderSearch(jarFile);
            // 追加成功后 JarFile 交由 JVM 持有用于后续类加载，此处不能关闭
            appendedJars.add(normalized);
            HotReloadLog.info("appended dependency jar to system class loader search path: " + normalized);
            appended.add(normalized);
        } catch (UnsupportedOperationException e) {
            closeQuietly(jarFile);
            unsupportedJars.add(normalized);
            HotReloadLog.warn("system class loader does not support appending search path (custom or non-standard "
                    + "system class loader, e.g. Spring Boot fat-jar LaunchedClassLoader), skip "
                    + normalized + ": " + e);
            unsupported.add(normalized);
        } catch (IOException | RuntimeException e) {
            closeQuietly(jarFile);
            HotReloadLog.warn("failed to append dependency jar " + normalized + ": " + e);
            failed.add(normalized);
        }
    }

    private static Path normalize(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        try {
            return absolute.toRealPath();
        } catch (IOException | RuntimeException e) {
            // 文件不存在或无权限时退回绝对路径，后续按跳过处理
            return absolute;
        }
    }

    private static boolean isJarFile(Path path) {
        try {
            return Files.isRegularFile(path) && isJarFileName(path.getFileName());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 判断文件名是否以 {@code .jar} 结尾（大小写不敏感，仅看文件名不看目录部分）。
     */
    static boolean isJarFileName(Path fileName) {
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString();
        return name.length() > JAR_SUFFIX.length()
                && name.toLowerCase(Locale.ROOT).endsWith(JAR_SUFFIX);
    }

    private static void closeQuietly(JarFile jarFile) {
        if (jarFile != null) {
            try {
                jarFile.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }
}
