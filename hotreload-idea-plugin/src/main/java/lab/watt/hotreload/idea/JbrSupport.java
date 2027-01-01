package lab.watt.hotreload.idea;

import com.intellij.openapi.application.PathManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * 判断运行配置使用的 JDK 是否是 JetBrains Runtime（JBR 支持增强类重定义）。
 */
final class JbrSupport {

    private JbrSupport() {
    }

    /**
     * 定位 IDEA 自带的 JetBrains Runtime 目录；找不到时返回 null。
     */
    static Path bundledJbrPath() {
        try {
            String bundled = PathManager.getBundledRuntimePath();
            Path path = bundled == null || bundled.isBlank() ? null : Path.of(bundled);
            if (isUsableJbr(path)) {
                return path.toAbsolutePath().normalize();
            }
        } catch (Throwable ignored) {
            // fallback below
        }
        try {
            Path fallback = Path.of(PathManager.getHomePath(), "jbr");
            if (isUsableJbr(fallback)) {
                return fallback.toAbsolutePath().normalize();
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    private static boolean isUsableJbr(Path path) {
        return path != null && Files.isDirectory(path) && isJetBrainsRuntime(path.toString());
    }

    /**
     * 在设置中启用「使用 IDEA 自带 JBR + 结构热更模式」；未找到可用 JBR 时返回 false 且不修改设置。
     */
    static boolean enableBundledStructureMode(HotReloadSettings settings) {
        if (settings == null || bundledJbrPath() == null) {
            return false;
        }
        settings.setUseBundledJbr(true);
        settings.setRunMode("structure");
        return true;
    }

    static boolean isJetBrainsRuntime(String jdkHome) {
        if (jdkHome == null || jdkHome.isBlank()) {
            return false;
        }
        String normalized = jdkHome.toLowerCase(Locale.ROOT).replace('\\', '/');
        if (normalized.contains("jbr") || normalized.contains("jetbrains")) {
            return true;
        }
        try {
            Path release = Path.of(jdkHome, "release");
            if (Files.isRegularFile(release)) {
                String text = Files.readString(release, StandardCharsets.UTF_8);
                return text.contains("JetBrains") || text.contains("JBR");
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return false;
    }
}