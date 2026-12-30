package lab.watt.hotreload.core.deps;

import lab.watt.hotreload.core.HotReloadLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 依赖投递目录（deps dir）下清单文件 {@code hotreload-deps.txt} 的解析与合并工具。
 *
 * <p>清单格式约定：
 * <ul>
 *   <li>UTF-8 文本，每行一个依赖 jar 的绝对路径；</li>
 *   <li>空行与 {@code #} 开头的注释行忽略；行首 UTF-8 BOM 会被去掉；</li>
 *   <li>非绝对路径、非 {@code .jar} 文件名、非法路径等「坏行」按 debug 日志忽略，不影响其它行；</li>
 *   <li>解析结果按出现顺序去重（按规范化绝对路径比较，平台路径大小写语义由 {@link Path} 决定）。</li>
 * </ul>
 *
 * <p>合并约定：已有文本原样保留（包括注释、空行与原有路径行），只把不在已有清单中的新 jar 路径追加到末尾；
 * 没有新增时原样返回已有文本（{@link MergeResult#changed()} 为 false）。首次创建（已有文本为空）时会写入一行说明注释。
 *
 * <p>该类只做路径文本层面的纯逻辑，不访问文件系统（{@link #read(Path)} 除外），供 IDE 插件与测试复用。
 */
public final class DependencyManifest {

    /**
     * deps 目录下的依赖清单文件名。
     */
    public static final String FILE_NAME = "hotreload-deps.txt";

    /**
     * 首次创建清单时写入的说明注释（以 {@code #} 开头，解析时忽略）。
     */
    public static final String HEADER =
            "# HotReload 依赖清单：每行一个依赖 jar 的绝对路径，# 开头为注释，空行忽略";

    private DependencyManifest() {
    }

    /**
     * 判断文件名是否为依赖清单文件名 {@code hotreload-deps.txt}。
     */
    public static boolean isManifestFileName(Path fileName) {
        return fileName != null && FILE_NAME.equals(fileName.toString());
    }

    /**
     * 判断路径文件名是否以 {@code .jar} 结尾（大小写不敏感）。
     */
    public static boolean isJarPath(Path path) {
        if (path == null) {
            return false;
        }
        return DependencyJarAppender.isJarFileName(path.getFileName());
    }

    /**
     * 读取并解析清单文件；文件不存在、不可读或解析异常时返回空列表（不影响调用方）。
     *
     * @param manifestFile 清单文件路径
     * @return 清单中合法的 jar 绝对路径（按出现顺序去重）
     */
    public static List<Path> read(Path manifestFile) {
        if (manifestFile == null) {
            return List.of();
        }
        try {
            if (!Files.isRegularFile(manifestFile)) {
                HotReloadLog.debug("dependency manifest not found, ignored: " + manifestFile);
                return List.of();
            }
            return parse(Files.readString(manifestFile, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            HotReloadLog.debug("cannot read dependency manifest " + manifestFile + ": " + e);
            return List.of();
        }
    }

    /**
     * 解析清单文本：忽略空行、{@code #} 开头注释与坏行，返回合法的 jar 绝对路径（按出现顺序去重）。
     * 纯文本逻辑，不访问文件系统。
     */
    public static List<Path> parse(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        Set<Path> result = new LinkedHashSet<>();
        for (String rawLine : text.split("\\R", -1)) {
            String line = rawLine;
            if (line.startsWith("\uFEFF")) {
                line = line.substring(1);
            }
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            Path jar = parseJarLine(line);
            if (jar != null) {
                result.add(jar);
            }
        }
        return List.copyOf(result);
    }

    /**
     * 把新解析到的依赖 jar 合并进已有清单文本，返回合并后的完整文本与本次新增的路径。
     * 已有文本原样保留，新增路径按传入顺序追加并去重；没有新增时返回原文且 {@link MergeResult#added()} 为空。
     *
     * @param existingText 已有清单文本（文件不存在或为空可传 {@code null}/空串）
     * @param jars         当前解析到的依赖 jar 路径（允许包含 null、重复、非绝对或非 jar 路径，均被忽略过滤）
     * @return 合并结果
     */
    public static MergeResult merge(String existingText, Collection<Path> jars) {
        String existing = existingText == null ? "" : existingText;
        Set<Path> seen = new LinkedHashSet<>(parse(existing));
        List<Path> added = new ArrayList<>();
        if (jars != null) {
            for (Path raw : jars) {
                if (raw == null) {
                    continue;
                }
                Path normalized = normalizeCandidate(raw);
                if (normalized == null) {
                    continue;
                }
                if (seen.add(normalized)) {
                    added.add(normalized);
                }
            }
        }
        if (added.isEmpty()) {
            return new MergeResult(existing, added);
        }
        StringBuilder out = new StringBuilder(existing.length() + added.size() * 80);
        if (existing.isBlank()) {
            out.append(HEADER).append('\n');
        } else {
            out.append(existing);
            if (!existing.endsWith("\n")) {
                out.append('\n');
            }
        }
        for (Path jar : added) {
            out.append(jar).append('\n');
        }
        return new MergeResult(out.toString(), added);
    }

    private static Path parseJarLine(String line) {
        try {
            Path path = Path.of(line).normalize();
            if (!path.isAbsolute()) {
                HotReloadLog.debug("ignore non-absolute dependency manifest line: " + line);
                return null;
            }
            if (!isJarPath(path)) {
                HotReloadLog.debug("ignore non-jar dependency manifest line: " + line);
                return null;
            }
            return path;
        } catch (RuntimeException e) {
            HotReloadLog.debug("ignore invalid dependency manifest line: " + line + " (" + e + ")");
            return null;
        }
    }

    private static Path normalizeCandidate(Path raw) {
        try {
            if (!raw.isAbsolute()) {
                HotReloadLog.debug("ignore non-absolute dependency candidate: " + raw);
                return null;
            }
            Path normalized = raw.normalize();
            if (!isJarPath(normalized)) {
                HotReloadLog.debug("ignore non-jar dependency candidate: " + raw);
                return null;
            }
            return normalized;
        } catch (RuntimeException e) {
            HotReloadLog.debug("ignore invalid dependency candidate path: " + raw + " (" + e + ")");
            return null;
        }
    }

    /**
     * 合并结果快照。
     *
     * @param content 合并后的完整清单文本（无新增时与已有文本相同）
     * @param added   本次新增并追加的 jar 路径（规范化绝对路径，按传入顺序）
     */
    public record MergeResult(String content, List<Path> added) {

        public MergeResult {
            content = content == null ? "" : content;
            added = List.copyOf(added == null ? List.of() : added);
        }

        /**
         * 是否有新增内容需要写回清单文件。
         */
        public boolean changed() {
            return !added.isEmpty();
        }
    }
}
