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
        public int controlPort = 17865;
        public String controlToken = "";
        /** JBR 预检运行模式：structure / method-body。默认 structure（与之前自动追加增强参数行为一致）。 */
        public String runMode = "structure";
        /** 是否自动使用 IDEA 自带 JBR 运行（不修改项目 SDK 与运行配置）。 */
        public boolean useBundledJbr = false;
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

    public int getControlPort() {
        return state.controlPort;
    }

    public void setControlPort(int controlPort) {
        state.controlPort = controlPort;
    }

    public String getControlToken() {
        return state.controlToken == null ? "" : state.controlToken;
    }

    public void setControlToken(String controlToken) {
        state.controlToken = controlToken == null ? "" : controlToken;
    }

    /** 获取运行模式：structure（JBR 结构热更，默认）/ method-body（方法体极速）。 */
    public String getRunMode() {
        String mode = state.runMode;
        if (mode == null || mode.isBlank()) {
            return "structure";
        }
        return mode;
    }

    public void setRunMode(String runMode) {
        state.runMode = (runMode == null || runMode.isBlank()) ? "structure" : runMode;
    }

    public boolean isUseBundledJbr() {
        return state.useBundledJbr;
    }

    public void setUseBundledJbr(boolean useBundledJbr) {
        state.useBundledJbr = useBundledJbr;
    }
}