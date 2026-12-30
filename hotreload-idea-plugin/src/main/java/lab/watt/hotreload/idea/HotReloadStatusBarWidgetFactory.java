package lab.watt.hotreload.idea;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.StatusBarWidget;
import com.intellij.openapi.wm.StatusBarWidgetFactory;

/**
 * 注册状态栏小组件，并拉起状态轮询与动态 Attach 订阅。
 */
public final class HotReloadStatusBarWidgetFactory implements StatusBarWidgetFactory {

    @Override
    public String getId() {
        return HotReloadStatusBarWidget.ID;
    }

    @Override
    public String getDisplayName() {
        return "HotReload";
    }

    @Override
    public boolean isAvailable(Project project) {
        return true;
    }

    @Override
    public StatusBarWidget createWidget(Project project) {
        HotReloadStatusMonitor.getInstance(project).start();
        return new HotReloadStatusBarWidget(project);
    }

    @Override
    public void disposeWidget(StatusBarWidget widget) {
        widget.dispose();
    }
}
