package lab.watt.hotreload.idea.action;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vfs.VirtualFile;
import lab.watt.hotreload.idea.HotReloadConfigTemplate;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Project View 右键动作：在选中的 src/main/resources 或 src/test/resources 目录生成 hotreload.properties 模板。
 */
public final class GenerateHotReloadConfigAction extends AnAction {

    private static final String FILE_NAME = "hotreload.properties";
    private static final String TITLE = "HotReload 配置模板";

    @Override
    public @NotNull ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void update(@NotNull AnActionEvent event) {
        boolean available = targetDirectory(event) != null;
        event.getPresentation().setVisible(available);
        event.getPresentation().setEnabled(available);
    }

    @Override
    public void actionPerformed(@NotNull AnActionEvent event) {
        Project project = event.getProject();
        VirtualFile directory = targetDirectory(event);
        if (project == null || directory == null) {
            return;
        }
        if (directory.findChild(FILE_NAME) != null) {
            showMessage(project, "当前资源目录已存在 " + FILE_NAME + "，未覆盖。", Messages.getWarningIcon());
            return;
        }

        AtomicReference<String> error = new AtomicReference<>();
        AtomicReference<Boolean> exists = new AtomicReference<>(Boolean.FALSE);
        WriteCommandAction.runWriteCommandAction(project, () -> {
            if (directory.findChild(FILE_NAME) != null) {
                exists.set(Boolean.TRUE);
                return;
            }
            try {
                VirtualFile file = directory.createChildData(this, FILE_NAME);
                file.setBinaryContent(HotReloadConfigTemplate.build().getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                error.set(e.getMessage() == null ? e.toString() : e.getMessage());
            } catch (Throwable t) {
                error.set(t.toString());
            }
        });

        if (Boolean.TRUE.equals(exists.get())) {
            showMessage(project, "当前资源目录已存在 " + FILE_NAME + "，未覆盖。", Messages.getWarningIcon());
        } else if (error.get() != null) {
            showMessage(project, "生成 " + FILE_NAME + " 失败：" + error.get(), Messages.getErrorIcon());
        } else {
            showMessage(project, "已生成 " + directory.getPath() + "/" + FILE_NAME + "（UTF-8）。", Messages.getInformationIcon());
        }
    }

    private static void showMessage(Project project, String message, javax.swing.Icon icon) {
        Messages.showMessageDialog(project, message, TITLE, icon);
    }

    private static VirtualFile targetDirectory(AnActionEvent event) {
        try {
            Project project = event.getProject();
            if (project == null || project.isDisposed()) {
                return null;
            }
            VirtualFile file = event.getData(CommonDataKeys.VIRTUAL_FILE);
            if (file == null || !file.isValid()) {
                return null;
            }
            VirtualFile directory = file.isDirectory() ? file : file.getParent();
            if (directory == null || !directory.isValid() || !directory.isDirectory()) {
                return null;
            }
            return isResourceDirectory(directory) ? directory : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isResourceDirectory(VirtualFile directory) {
        String path = directory.getPath().replace('\\', '/').toLowerCase(Locale.ROOT);
        while (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path.equals("src/main/resources")
                || path.endsWith("/src/main/resources")
                || path.equals("src/test/resources")
                || path.endsWith("/src/test/resources");
    }
}
