package lab.watt.hotreload.idea;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 依赖清单文件 {@code hotreload-deps.txt} 的纯 JDK 解析/合并逻辑（插件模块不依赖 hotreload-core，
 * 与 core 的 {@code lab.watt.hotreload.core.deps.DependencyManifest} 保持同一格式约定）。
 *
 * <p>清单格式：UTF-8 文本，每行一个依赖 jar 的绝对路径；空行与 {@code #} 开头注释忽略；
 * 非绝对路径、非 {@code .jar} 文件名、非法路径等坏行忽略。合并时保留已有文本原样，只追加新增 jar 路径。
 */
final class HotReloadDepsManifest {

    /**
     * deps 目录下的依赖清单文件名（与 agent 侧 DependencyJarWatcher/DependencyManifest 约定一致）。
     */
    static final String FILE_NAME = "hotreload-deps.txt";

    /**
     * 首次创建清单时写入的说明注释。
     */
    static final String HEADER =
            "# HotReload 依赖清单：每行一个依赖 jar 的绝对路径，# 开头为注释，空行忽略";

    private static final String JAR_SUFFIX = ".jar";

    private HotReloadDepsManifest() {
    }

    static boolean isJarPath(Path path) {
        if (path == null) {
            return false;
        }
        Path fileName = path.getFileName();
        if (fileName == null) {
            return false;
        }
        String name = fileName.toString();
        return name.length() > JAR_SUFFIX.length()
                && name.toLowerCase(Locale.ROOT).endsWith(JAR_SUFFIX);
    }

    /**
     * 解析清单文本，返回合法的 jar 绝对路径（按出现顺序去重）。
     */
    static List<Path> parse(String text) {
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
     * 把当前解析到的依赖 jar 合并进已有清单文本：保留已有文本，只追加不在已有清单中的新 jar 路径。
     */
    static MergeResult merge(String existingText, Collection<Path> jars) {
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
            if (!path.isAbsolute() || !isJarPath(path)) {
                return null;
            }
            return path;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Path normalizeCandidate(Path raw) {
        try {
            if (!raw.isAbsolute()) {
                return null;
            }
            Path normalized = raw.normalize();
            return isJarPath(normalized) ? normalized : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 合并结果。
     *
     * @param content 合并后的完整清单文本（无新增时与已有文本相同）
     * @param added   本次新增并追加的 jar 路径
     */
    record MergeResult(String content, List<Path> added) {

        MergeResult {
            content = content == null ? "" : content;
            added = List.copyOf(added == null ? List.of() : added);
        }

        boolean changed() {
            return !added.isEmpty();
        }
    }
}
