package lab.watt.hotreload.idea;

import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.project.Project;

import java.nio.file.Path;

/**
 * 插件与 agent 共享的本地路径约定（都放在 IDEA 系统目录 hotreload/ 下）。
 */
final class HotReloadPaths {

    private HotReloadPaths() {
    }

    static Path stateDir() {
        return Path.of(PathManager.getSystemPath(), "hotreload");
    }

    static Path statusFile(Project project) {
        return stateDir().resolve("status-" + projectDirName(project) + ".properties");
    }

    /**
     * 每个项目独立的依赖投递目录：{@code <IDEA 系统目录>/hotreload/deps/<项目名>}，
     * 与状态文件一样按项目隔离，避免多项目共用同一份依赖清单。
     */
    static Path depsDir(Project project) {
        return stateDir().resolve("deps").resolve(projectDirName(project));
    }

    /**
     * 项目的依赖清单文件：{@code <depsDir>/hotreload-deps.txt}。
     */
    static Path depsManifest(Project project) {
        return depsDir(project).resolve(HotReloadDepsManifest.FILE_NAME);
    }

    private static String projectDirName(Project project) {
        String name = project == null ? null : project.getName();
        if (name == null || name.isBlank()) {
            return "default";
        }
        return name.replaceAll("[^A-Za-z0-9_.-]", "_");
    }
}
