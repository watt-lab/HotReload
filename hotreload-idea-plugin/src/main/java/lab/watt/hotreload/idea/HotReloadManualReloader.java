package lab.watt.hotreload.idea;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ModuleRootManager;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.roots.ProjectRootManager;
import com.intellij.openapi.vfs.VirtualFile;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * 工具窗口“手动重载”动作：遍历项目源码根同步资源文件并编译 Java 源码，让运行中的 agent 检测变化并热重载。
 */
final class HotReloadManualReloader {

    private static final Logger LOG = Logger.getInstance(HotReloadManualReloader.class);

    record Result(boolean success, String message) {
    }

    private record ResourceTarget(Module module, VirtualFile sourceRoot, VirtualFile file) {
    }

    private record Collected(List<VirtualFile> javaFiles, List<ResourceTarget> resources) {
    }

    private HotReloadManualReloader() {
    }

    /**
     * 在后台线程执行手动重载，完成后通过 callback 返回结果（callback 在后台线程被调用）。
     */
    static void trigger(Project project, Consumer<Result> callback) {
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            Result result;
            try {
                result = doReload(project);
            } catch (Throwable t) {
                LOG.warn("HotReload manual reload failed: " + t, t);
                result = new Result(false, "手动重载失败：" + t.getMessage());
            }
            if (callback != null) {
                try {
                    callback.accept(result);
                } catch (Throwable t) {
                    LOG.debug("HotReload manual reload callback failed: " + t);
                }
            }
        });
    }

    private static Result doReload(Project project) {
        HotReloadSettings settings = HotReloadSettings.getInstance();
        if (settings == null || !settings.isEnabled()) {
            return new Result(false, "HotReload 已禁用，未执行手动重载");
        }
        if (project == null || project.isDisposed() || !project.isInitialized()) {
            return new Result(false, "项目不可用，未执行手动重载");
        }
        HotReloadStatusMonitor monitor = null;
        try {
            monitor = HotReloadStatusMonitor.getInstance(project);
            if (monitor != null) {
                monitor.start();
            }
        } catch (Throwable t) {
            LOG.debug("HotReload manual reload cannot start status monitor: " + t);
        }

        Collected collected;
        try {
            collected = ReadAction.computeBlocking(() -> collect(project));
        } catch (Throwable t) {
            LOG.warn("HotReload manual reload cannot collect project sources: " + t, t);
            return new Result(false, "手动重载失败：无法收集项目源码文件（" + t.getMessage() + "）");
        }
        if (collected == null) {
            return new Result(false, "手动重载失败：无法收集项目源码文件");
        }

        int syncedResources = 0;
        for (ResourceTarget target : collected.resources()) {
            try {
                Boolean synced = ReadAction.computeBlocking(() ->
                        HotReloadSaveListener.syncResource(target.module(), target.sourceRoot(), target.file()));
                if (Boolean.TRUE.equals(synced)) {
                    syncedResources++;
                }
            } catch (Throwable t) {
                LOG.warn("HotReload manual reload resource sync failed for "
                        + target.file().getPath() + ": " + t, t);
            }
        }

        HotReloadSettings latest = HotReloadSettings.getInstance();
        if (latest == null || !latest.isEnabled()) {
            return new Result(false, "HotReload 已禁用，手动重载已中止");
        }

        List<VirtualFile> javaFiles = collected.javaFiles();
        boolean compileOk = true;
        if (!javaFiles.isEmpty()) {
            compileOk = HotReloadSaveListener.compileFiles(project, javaFiles);
        }

        String summary = "编译 " + javaFiles.size() + " 个 Java 文件，同步 " + syncedResources + " 个资源文件";
        if (!compileOk) {
            return new Result(false, "手动重载失败：编译存在错误或超时（" + summary + "）");
        }

        String agentHint = "";
        try {
            HotReloadStatusMonitor.Snapshot snapshot = monitor == null ? null : monitor.snapshot();
            if (snapshot == null || snapshot.status().isEmpty()) {
                agentHint = "；未检测到运行中的 agent，热重载可能不会发生";
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return new Result(true, "手动重载已触发：" + summary + agentHint);
    }

    private static Collected collect(Project project) {
        List<VirtualFile> javaFiles = new ArrayList<>();
        List<ResourceTarget> resources = new ArrayList<>();
        ProjectFileIndex index = ProjectRootManager.getInstance(project).getFileIndex();
        for (Module module : ModuleManager.getInstance(project).getModules()) {
            for (VirtualFile sourceRoot : ModuleRootManager.getInstance(module).getSourceRoots(false)) {
                if (sourceRoot == null || !sourceRoot.isValid()) {
                    continue;
                }
                collectDirectory(module, index, sourceRoot, sourceRoot, javaFiles, resources);
            }
        }
        return new Collected(javaFiles, resources);
    }

    private static void collectDirectory(Module module,
                                         ProjectFileIndex index,
                                         VirtualFile sourceRoot,
                                         VirtualFile directory,
                                         List<VirtualFile> javaFiles,
                                         List<ResourceTarget> resources) {
        VirtualFile[] children = directory.getChildren();
        if (children == null) {
            return;
        }
        for (VirtualFile child : children) {
            if (child == null || !child.isValid()) {
                continue;
            }
            if (child.isDirectory()) {
                collectDirectory(module, index, sourceRoot, child, javaFiles, resources);
                continue;
            }
            String extension = child.getExtension() == null ? "" : child.getExtension().toLowerCase(Locale.ROOT);
            if ("java".equals(extension)) {
                if (index.isInSource(child)) {
                    javaFiles.add(child);
                }
            } else if (HotReloadSaveListener.RESOURCE_EXTENSIONS.contains(extension)) {
                resources.add(new ResourceTarget(module, sourceRoot, child));
            }
        }
    }
}
