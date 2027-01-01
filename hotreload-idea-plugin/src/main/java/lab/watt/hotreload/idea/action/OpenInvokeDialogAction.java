package lab.watt.hotreload.idea.action;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.project.Project;
import lab.watt.hotreload.idea.HotReloadInvokeDialog;

/**
 * 打开 HotReload 方法调用面板动作。
 */
public final class OpenInvokeDialogAction extends AnAction {

    @Override
    public ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void update(AnActionEvent event) {
        Project project = event.getData(CommonDataKeys.PROJECT);
        event.getPresentation().setEnabled(project != null && !project.isDisposed());
    }

    @Override
    public void actionPerformed(AnActionEvent event) {
        Project project = event.getData(CommonDataKeys.PROJECT);
        if (project != null && !project.isDisposed()) {
            HotReloadInvokeDialog.show(project);
        }
    }
}
