package lab.watt.hotreload.idea;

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