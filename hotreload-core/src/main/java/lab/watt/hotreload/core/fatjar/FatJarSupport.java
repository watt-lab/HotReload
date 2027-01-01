package lab.watt.hotreload.core.fatjar;

import lab.watt.hotreload.core.HotReloadLog;
import lab.watt.hotreload.core.watch.FileChange;
import lab.watt.hotreload.core.watch.FileChangeKind;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Spring Boot fat-jar 适配的纯逻辑工具：识别 fat-jar、解压 BOOT-INF/classes、快照与 diff。
 * 不启动线程、不依赖全局状态，便于单元测试。
 */
public final class FatJarSupport {

    /**
     * Spring Boot 可执行 jar 中应用类与资源的固定前缀。
     */
    public static final String BOOT_INF_CLASSES_PREFIX = "BOOT-INF/classes/";

    /**
     * Spring Boot 可执行 jar 中依赖 jar 的前缀。
     */
    public static final String BOOT_INF_LIB_PREFIX = "BOOT-INF/lib/";

    /**
     * 单个条目的快照：以解压后的字节数与 CRC32 判断内容是否变化。
     */
    public record EntrySnapshot(long size, long crc32) {
    }

    /**
     * 启动阶段准备完毕的 fat-jar 信息：jar 路径、解压后的 classes 根目录与初始快照。
     */
    public record PreparedFatJar(Path jarPath, Path classesRoot, Map<String, EntrySnapshot> snapshot) {
    }

    private FatJarSupport() {
    }

    /**
     * 解析并检测 Spring Boot fat-jar：优先使用显式配置的 hotreload.fatjar，其次扫描 java.class.path 中的 .jar。
     * 找不到或不是合法 fat-jar 时返回空，不抛异常。
     */
    public static Optional<Path> detect(Path configuredJar, String classPath) {
        if (configuredJar != null) {
            Path normalized = configuredJar.toAbsolutePath().normalize();
            if (!Files.isRegularFile(normalized)) {
                HotReloadLog.warn("configured hotreload.fatjar does not exist: " + normalized);
            } else if (isFatJar(normalized)) {
                return Optional.of(normalized);
            } else {
                HotReloadLog.warn("configured hotreload.fatjar is not a Spring Boot fat-jar (missing "
                        + BOOT_INF_CLASSES_PREFIX + "): " + normalized);
            }
        }
        if (classPath == null || classPath.isBlank()) {
            return Optional.empty();
        }
        for (String entry : classPath.split(Pattern.quote(File.pathSeparator))) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            Path candidate;
            try {
                candidate = Paths.get(trimmed).toAbsolutePath().normalize();
            } catch (InvalidPathException e) {
                continue;
            }
            Path fileName = candidate.getFileName();
            if (fileName == null || !fileName.toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
                continue;
            }
            if (isFatJar(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    /**
     * 判断给定 jar 是否为 Spring Boot 可执行 fat-jar：zip 内存在 {@code BOOT-INF/classes/} 条目。
     * 非 zip、损坏或不可读文件一律返回 false，不抛异常。
     */
    public static boolean isFatJar(Path candidate) {
        if (candidate == null || !Files.isRegularFile(candidate)) {
            return false;
        }
        try (ZipFile zip = new ZipFile(candidate.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.startsWith(BOOT_INF_CLASSES_PREFIX)) {
                    return true;
                }
            }
            return false;
        } catch (IOException | RuntimeException e) {
            HotReloadLog.debug("not a readable zip/fat-jar " + candidate + ": " + e);
            return false;
        }
    }

    /**
     * 把 fat-jar 内 {@code BOOT-INF/classes/} 下的全部非目录条目解压到 classesRoot（保留相对目录结构），
     * 返回以 '/' 分隔的相对路径为键的快照。zip 无法打开或条目读取失败时抛出 IOException，由调用方决定重试或跳过。
     */
    public static Map<String, EntrySnapshot> extract(Path fatJar, Path classesRoot) throws IOException {
        Objects.requireNonNull(fatJar, "fatJar");
        Objects.requireNonNull(classesRoot, "classesRoot");
        Path root = classesRoot.toAbsolutePath().normalize();
        Files.createDirectories(root);
        Map<String, EntrySnapshot> snapshot = new TreeMap<>();
        try (ZipFile zip = new ZipFile(fatJar.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (!name.startsWith(BOOT_INF_CLASSES_PREFIX)) {
                    continue;
                }
                String relative = name.substring(BOOT_INF_CLASSES_PREFIX.length()).replace('\\', '/');
                if (relative.isEmpty()) {
                    continue;
                }
                Path target = resolveSafe(root, relative);
                if (target == null) {
                    HotReloadLog.warn("skip unsafe fat-jar entry: " + name);
                    continue;
                }
                try {
                    snapshot.put(relative, extractEntry(zip, entry, target));
                } catch (IOException e) {
                    try {
                        Files.deleteIfExists(target);
                    } catch (IOException ignored) {
                        // 清理失败不影响向上抛出原始异常
                    }
                    throw new IOException("failed to extract " + name + " from " + fatJar + ": " + e.getMessage(), e);
                }
            }
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(snapshot));
    }

    /**
     * 统计 fat-jar 内 {@code BOOT-INF/lib/*.jar} 依赖条目快照（相对名 -> size/crc32），
     * 优先读取 Zip 中央目录元数据（不真正解压依赖 jar），仅在元数据缺失时回退流式计算。
     */
    public static Map<String, EntrySnapshot> snapshotLibs(Path fatJar) throws IOException {
        return snapshotEntries(fatJar, BOOT_INF_LIB_PREFIX);
    }

    /**
     * 统计 fat-jar 内 {@code BOOT-INF/classes/} 条目元数据快照，用于在纯依赖变化时跳过 classes 解压。
     */
    public static Map<String, EntrySnapshot> snapshotClassesMeta(Path fatJar) throws IOException {
        return snapshotEntries(fatJar, BOOT_INF_CLASSES_PREFIX);
    }

    private static Map<String, EntrySnapshot> snapshotEntries(Path fatJar, String prefix) throws IOException {
        Objects.requireNonNull(fatJar, "fatJar");
        Map<String, EntrySnapshot> snapshot = new TreeMap<>();
        try (ZipFile zip = new ZipFile(fatJar.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (!name.startsWith(prefix)) {
                    continue;
                }
                String relative = name.substring(prefix.length()).replace('\\', '/');
                if (relative.isEmpty()) {
                    continue;
                }
                snapshot.put(relative, entrySnapshot(zip, entry));
            }
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(snapshot));
    }

    private static EntrySnapshot entrySnapshot(ZipFile zip, ZipEntry entry) throws IOException {
        long size = entry.getSize();
        long crc = entry.getCrc();
        if (size >= 0 && crc >= 0) {
            return new EntrySnapshot(size, crc);
        }
        return streamSnapshot(zip, entry);
    }

    private static EntrySnapshot streamSnapshot(ZipFile zip, ZipEntry entry) throws IOException {
        CRC32 crc = new CRC32();
        long size = 0L;
        byte[] buffer = new byte[8192];
        try (InputStream in = zip.getInputStream(entry)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                crc.update(buffer, 0, read);
                size += read;
            }
        }
        return new EntrySnapshot(size, crc.getValue());
    }

    /**
     * 对比前后两份条目快照，产出需要回放的 FileChange 列表：
     * 先按相对路径排序输出新增/修改（CREATE/MODIFY），再按相对路径排序输出删除（DELETE）。
     * 文件路径均为 classesRoot 下的绝对规范化路径，root 为 classesRoot 自身。
     */
    public static List<FileChange> diff(Map<String, EntrySnapshot> previous,
                                        Map<String, EntrySnapshot> current,
                                        Path classesRoot) {
        Objects.requireNonNull(previous, "previous");
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(classesRoot, "classesRoot");
        Path root = classesRoot.toAbsolutePath().normalize();
        List<FileChange> changes = new ArrayList<>();
        for (Map.Entry<String, EntrySnapshot> entry : new TreeMap<>(current).entrySet()) {
            String relative = entry.getKey();
            EntrySnapshot oldState = previous.get(relative);
            FileChangeKind kind;
            if (oldState == null) {
                kind = FileChangeKind.CREATE;
            } else if (!oldState.equals(entry.getValue())) {
                kind = FileChangeKind.MODIFY;
            } else {
                kind = null;
            }
            if (kind != null) {
                changes.add(new FileChange(root.resolve(relative).normalize(), root, kind));
            }
        }
        for (String relative : new TreeSet<>(previous.keySet())) {
            if (!current.containsKey(relative)) {
                changes.add(new FileChange(root.resolve(relative).normalize(), root, FileChangeKind.DELETE));
            }
        }
        return changes;
    }

    /**
     * 递归删除目录（用于清理临时解压目录与暂存目录），失败仅记录 debug 日志。
     */
    public static void deleteRecursively(Path directory) {
        if (directory == null || !Files.exists(directory)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(directory)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    HotReloadLog.debug("failed to delete " + path + ": " + e);
                }
            });
        } catch (IOException e) {
            HotReloadLog.debug("failed to clean directory " + directory + ": " + e);
        }
    }

    private static EntrySnapshot extractEntry(ZipFile zip, ZipEntry entry, Path target) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        CRC32 crc = new CRC32();
        long size = 0L;
        byte[] buffer = new byte[8192];
        try (InputStream in = zip.getInputStream(entry);
             OutputStream out = Files.newOutputStream(target,
                     StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                crc.update(buffer, 0, read);
                out.write(buffer, 0, read);
                size += read;
            }
        }
        return new EntrySnapshot(size, crc.getValue());
    }

    private static Path resolveSafe(Path root, String relative) {
        if (relative.startsWith("/") || relative.indexOf(':') >= 0) {
            return null;
        }
        Path rel;
        try {
            rel = Paths.get(relative);
        } catch (InvalidPathException e) {
            return null;
        }
        if (rel.isAbsolute()) {
            return null;
        }
        for (Path part : rel) {
            if ("..".equals(part.toString())) {
                return null;
            }
        }
        Path target = root.resolve(rel).normalize();
        if (!target.startsWith(root)) {
            return null;
        }
        return target;
    }
}
