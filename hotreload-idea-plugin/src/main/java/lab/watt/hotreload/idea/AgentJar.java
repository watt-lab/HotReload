package lab.watt.hotreload.idea;

import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.diagnostic.Logger;

import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 把打包在插件里的 hotreload-agent.jar 释放到系统目录，返回可传给 -javaagent 的路径。
 */
final class AgentJar {

    private static final Logger LOG = Logger.getInstance(AgentJar.class);

    private static volatile Path extracted;

    private AgentJar() {
    }

    static synchronized Path resolve() {
        if (extracted != null && Files.isRegularFile(extracted)) {
            return extracted;
        }
        try {
            URL resource = AgentJar.class.getResource("/agent/hotreload-agent.jar");
            if (resource == null) {
                LOG.warn("HotReload agent jar is not bundled in plugin resources");
                return null;
            }
            // 每次 IDE 启动后首次解析时用插件内置的新 jar 覆盖旧副本，避免插件升级后仍用旧 agent
            Path target = Path.of(PathManager.getSystemPath(), "hotreload", "hotreload-agent.jar");
            Files.createDirectories(target.getParent());
            try (InputStream in = resource.openStream()) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
            extracted = target;
            return target;
        } catch (Throwable t) {
            LOG.warn("cannot extract bundled HotReload agent: " + t, t);
            return null;
        }
    }
}