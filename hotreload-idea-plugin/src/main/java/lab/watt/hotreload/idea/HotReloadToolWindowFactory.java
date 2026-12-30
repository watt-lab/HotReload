package lab.watt.hotreload.idea;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;

/**
 * 注册底部 HotReload 工具窗口。
 */
public final class HotReloadToolWindowFactory implements ToolWindowFactory {

    @Override
    public void createToolWindowContent(Project project, ToolWindow toolWindow) {
        HotReloadStatusMonitor monitor = HotReloadStatusMonitor.getInstance(project);
        monitor.start();
        HotReloadToolWindowPanel panel = new HotReloadToolWindowPanel(project, monitor);
        ContentFactory contentFactory = ContentFactory.getInstance();
        Content content = contentFactory.createContent(panel.getComponent(), "", false);
        toolWindow.getContentManager().addContent(content);
        monitor.addListener(panel::refresh);
        panel.refresh();
    }
}
