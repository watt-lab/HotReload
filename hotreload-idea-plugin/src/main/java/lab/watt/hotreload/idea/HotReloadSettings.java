package lab.watt.hotreload.idea;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;

/**
 * 插件设置：是否自动挂载 agent、是否保存时自动编译。
 */
@State(name = "HotReloadSettings", storages = @Storage("hotreload.settings.xml"))
public final class HotReloadSettings implements PersistentStateComponent<HotReloadSettings.State> {

    public static final class State {
        public boolean enabled = true;
        public boolean compileOnSave = true;
        public boolean recompileConstants = true;
    }

    private State state = new State();

    public static HotReloadSettings getInstance() {
        return ApplicationManager.getApplication().getService(HotReloadSettings.class);
    }

    @Override
    public State getState() {
        return state;
    }

    @Override
    public void loadState(State state) {
        this.state = state;
    }

    public boolean isEnabled() {
        return state.enabled;
    }

    public void setEnabled(boolean enabled) {
        state.enabled = enabled;
    }

    public boolean isCompileOnSave() {
        return state.compileOnSave;
    }

    public void setCompileOnSave(boolean compileOnSave) {
        state.compileOnSave = compileOnSave;
    }

    public boolean isRecompileConstants() {
        return state.recompileConstants;
    }

    public void setRecompileConstants(boolean recompileConstants) {
        state.recompileConstants = recompileConstants;
    }
}