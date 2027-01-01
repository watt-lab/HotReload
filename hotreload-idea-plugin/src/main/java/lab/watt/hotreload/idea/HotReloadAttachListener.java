package lab.watt.hotreload.idea;

import com.intellij.execution.ExecutionListener;
import com.intellij.execution.process.BaseProcessHandler;
import com.intellij.execution.process.ProcessHandler;
import com.intellij.execution.runners.ExecutionEnvironment;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.sun.tools.attach.VirtualMachine;

import java.nio.file.Path;

/**
 * 动态 Attach 兜底：启动时没带 -javaagent 的 Java 进程，在运行期通过 Attach API 把 agent 挂上去。
 * 若进程已经带了 agent（系统属性 hotreload.agent.loaded=true）则跳过。
 */
public final class HotReloadAttachListener implements ExecutionListener {

    private static final Logger LOG = Logger.getInstance(HotReloadAttachListener.class);

    private final Project project;

    public HotReloadAttachListener(Project project) {
        this.project = project;
    }

    @Override
    public void processStarted(String executorId, ExecutionEnvironment environment, ProcessHandler processHandler) {
        try {
            if (!isEnabled()) {
                return;
            }
            // 避免调用实验性 API ProcessHandler.getNativePid()：本地 OS 进程直接从 BaseProcessHandler 取 JDK PID
            Process process = processHandler instanceof BaseProcessHandler<?> base ? base.getProcess() : null;
            long pid = process == null ? -1L : process.pid();
            if (pid > 0 && isEnabled()) {
                attachAsync(pid);
            }
        } catch (Throwable t) {
            LOG.debug("HotReload dynamic attach scheduling skipped: " + t);
        }
    }

    private static boolean isEnabled() {
        try {
            HotReloadSettings settings = HotReloadSettings.getInstance();
            return settings != null && settings.isEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    private void attachAsync(long pid) {
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                Thread.sleep(800L);
                if (!isEnabled()) {
                    return;
                }
                Path agent = AgentJar.resolve();
                if (agent == null) {
                    return;
                }
                if (!isEnabled()) {
                    return;
                }
                VirtualMachine vm = VirtualMachine.attach(String.valueOf(pid));
                try {
                    java.util.Properties properties = vm.getSystemProperties();
                    if (properties != null && "true".equals(properties.getProperty("hotreload.agent.loaded"))) {
                        return;
                    }
                    String statusFile = HotReloadPaths.statusFile(project).toAbsolutePath().toString();
                    vm.loadAgent(agent.toAbsolutePath().toString(), "hotreload.status-file=" + statusFile);
                    LOG.info("HotReload agent dynamically attached to pid " + pid);
                } finally {
                    try {
                        vm.detach();
                    } catch (Throwable ignored) {
                        // ignore
                    }
                }
            } catch (Throwable t) {
                LOG.info("HotReload dynamic attach not available for pid " + pid + ": " + t);
            }
        });
    }
}
