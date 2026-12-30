package lab.watt.hotreload.idea;

import com.intellij.execution.ExecutionException;
import com.intellij.execution.RunConfigurationExtension;
import com.intellij.execution.configurations.JavaParameters;
import com.intellij.execution.configurations.ParametersList;
import com.intellij.execution.configurations.RunConfigurationBase;
import com.intellij.execution.configurations.RunnerSettings;
import com.intellij.notification.Notification;
import com.intellij.notification.NotificationType;
import com.intellij.notification.Notifications;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 所有 Java Run/Debug 配置启动前自动追加 -javaagent:hotreload-agent.jar 与状态文件参数；
 * 检测到 JDK 是 JetBrains Runtime 时自动追加 -XX:+AllowEnhancedClassRedefinition。
 * 用户不需要任何额外按钮或手动修改 VM 参数。
 */
public final class HotReloadRunConfigurationExtension extends RunConfigurationExtension {

    private static final Logger LOG = Logger.getInstance(HotReloadRunConfigurationExtension.class);
    private static final String AGENT_MARKER = "hotreload-agent.jar";
    private static final String STATUS_PROPERTY = "-Dhotreload.status-file=";
    private static final String DEPS_DIR_PROPERTY = "-Dhotreload.deps-dir=";
    private static final String ENHANCED_FLAG = "-XX:+AllowEnhancedClassRedefinition";
    private static final Set<String> NOTIFIED_NON_JBR = ConcurrentHashMap.newKeySet();

    @Override
    @SuppressWarnings("rawtypes")
    public boolean isApplicableFor(RunConfigurationBase configuration) {
        return true;
    }

    @Override
    @SuppressWarnings("rawtypes")
    public boolean isEnabledFor(RunConfigurationBase configuration, RunnerSettings runnerSettings) {
        HotReloadSettings settings = HotReloadSettings.getInstance();
        return settings != null && settings.isEnabled();
    }

    @Override
    public <T extends RunConfigurationBase<?>> void updateJavaParameters(T configuration,
                                                                          JavaParameters parameters,
                                                                          RunnerSettings runnerSettings)
            throws ExecutionException {
        HotReloadSettings settings = HotReloadSettings.getInstance();
        if (settings == null || !settings.isEnabled()) {
            return;
        }
        try {
            ParametersList vm = parameters.getVMParametersList();
            String existing = vm.getParametersString();
            if (existing == null || !existing.contains(AGENT_MARKER)) {
                Path agent = AgentJar.resolve();
                if (agent == null) {
                    return;
                }
                vm.add("-javaagent:" + agent.toAbsolutePath());
                String jdkPath = safeJdkPath(parameters);
                if (JbrSupport.isJetBrainsRuntime(jdkPath)) {
                    if (!vm.hasParameter(ENHANCED_FLAG)) {
                        vm.add(ENHANCED_FLAG);
                    }
                } else {
                    LOG.info("HotReload agent attached; JDK is not JetBrains Runtime, only method body changes "
                            + "are supported unless the JDK supports enhanced class redefinition: " + jdkPath);
                    notifyNonJbrOnce(configuration.getProject(), jdkPath);
                }
            }
            tryAddStatusFile(configuration, vm);
            tryAddDepsDir(configuration, vm);
        } catch (Throwable t) {
            LOG.warn("HotReload failed to inject javaagent: " + t, t);
        }
    }

    private static void tryAddStatusFile(RunConfigurationBase<?> configuration, ParametersList vm) {
        try {
            if (vm.hasParameter(STATUS_PROPERTY + "-")) {
                return;
            }
            for (String parameter : vm.getParameters()) {
                if (parameter != null && parameter.startsWith(STATUS_PROPERTY)) {
                    return;
                }
            }
            Project project = configuration.getProject();
            String statusFile = HotReloadPaths.statusFile(project).toAbsolutePath().toString();
            vm.add(STATUS_PROPERTY + statusFile);
        } catch (Throwable t) {
            LOG.debug("HotReload cannot add status file property: " + t);
        }
    }

    /**
     * 追加 -Dhotreload.deps-dir（按项目隔离的依赖投递目录），并确保目录在 agent 启动前存在
     * （DependencyJarWatcher 在 depsDir 不存在时会告警并跳过监听）。
     */
    private static void tryAddDepsDir(RunConfigurationBase<?> configuration, ParametersList vm) {
        try {
            for (String parameter : vm.getParameters()) {
                if (parameter != null && parameter.startsWith(DEPS_DIR_PROPERTY)) {
                    return;
                }
            }
            Project project = configuration.getProject();
            Path depsDir = HotReloadPaths.depsDir(project).toAbsolutePath().normalize();
            Files.createDirectories(depsDir);
            vm.add(DEPS_DIR_PROPERTY + depsDir);
        } catch (Throwable t) {
            LOG.debug("HotReload cannot add deps dir property: " + t);
        }
    }

    private static String safeJdkPath(JavaParameters parameters) {
        try {
            return parameters.getJdkPath();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 同一项目 + JDK 只提示一次：非 JBR 仅支持方法体重载，结构改动需 JBR。
     */
    private static void notifyNonJbrOnce(Project project, String jdkPath) {
        try {
            String key = projectKey(project) + "|" + (jdkPath == null ? "" : jdkPath);
            if (!NOTIFIED_NON_JBR.add(key)) {
                return;
            }
            String content = "当前运行 JDK 不是 JetBrains Runtime，仅支持方法体重载；"
                    + "增删方法/字段、接口增删、首次修改父类等结构改动请使用 JBR"
                    + "（插件会自动追加 -XX:+AllowEnhancedClassRedefinition）。"
                    + "JBR 增强模式语义：新增实例字段对已有对象为默认值（0/null），初始化器仅对新对象生效；"
                    + "类层级变更受 JBR 构建与 GC 影响，再次修改父类仍需重启。"
                    + "JBR 性能建议：开发期可加 -XX:TieredStopAtLevel=1 缓解 JIT drain 尾延迟；"
                    + "只改方法体时可不启用 AllowEnhancedClassRedefinition。";
            Notification notification = new Notification("HotReload", "非 JetBrains Runtime",
                    content, NotificationType.WARNING);
            Notifications.Bus.notify(notification, project);
        } catch (Throwable t) {
            LOG.debug("HotReload cannot show non-JBR notification: " + t);
        }
    }

    private static String projectKey(Project project) {
        if (project == null) {
            return "<unknown>";
        }
        String basePath = project.getBasePath();
        if (basePath != null && !basePath.isBlank()) {
            return basePath;
        }
        return project.getLocationHash();
    }
}
