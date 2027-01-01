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
import com.intellij.openapi.projectRoots.JavaSdk;
import com.intellij.openapi.projectRoots.Sdk;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 所有 Java Run/Debug 配置启动前自动追加 -javaagent:hotreload-agent.jar 与状态文件参数。
 * 双运行模式（{@link HotReloadSettings#getRunMode()}）：
 * <ul>
 *   <li>structure（默认）：JBR 下自动追加 -XX:+AllowEnhancedClassRedefinition 与 -XX:TieredStopAtLevel=1；</li>
 *   <li>method-body：不追加增强参数，仅保留 javaagent/status-file/deps-dir 注入（方法体极速模式）。</li>
 * </ul>
 */
public final class HotReloadRunConfigurationExtension extends RunConfigurationExtension {

    private static final Logger LOG = Logger.getInstance(HotReloadRunConfigurationExtension.class);
    private static final String AGENT_MARKER = "hotreload-agent.jar";
    private static final String STATUS_PROPERTY = "-Dhotreload.status-file=";
    private static final String DEPS_DIR_PROPERTY = "-Dhotreload.deps-dir=";
    private static final String ENHANCED_FLAG = "-XX:+AllowEnhancedClassRedefinition";
    /** 结构热更模式推荐组合：限制编译层级，缓解 JIT drain 尾延迟。 */
    private static final String TIERED_STOP_AT_LEVEL = "-XX:TieredStopAtLevel=1";
    private static final String RESERVED_CODECACHE_PREFIX = "-XX:ReservedCodeCacheSize=";
    private static final String USE_CODECACHE_FLUSHING = "-XX:+UseCodeCacheFlushing";
    private static final String NO_CODECACHE_FLUSHING = "-XX:-UseCodeCacheFlushing";
    private static final String UNSAFE_MEMORY_ALLOW = "--sun-misc-unsafe-memory-access=allow";
    private static final Set<String> NOTIFIED_NON_JBR = ConcurrentHashMap.newKeySet();
    private static final Set<String> NOTIFIED_METHOD_BODY_NON_JBR = ConcurrentHashMap.newKeySet();
    private static volatile Sdk cachedBundledJbrSdk;
    private static volatile String cachedBundledJbrHome;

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
            String runMode = settings.getRunMode();
            if ("structure".equals(runMode) && settings.isUseBundledJbr()
                    && !JbrSupport.isJetBrainsRuntime(safeJdkPath(parameters))) {
                Sdk bundledJbr = bundledJbrSdk();
                if (bundledJbr != null) {
                    parameters.setJdk(bundledJbr);
                    LOG.info("HotReload switched run JDK to bundled JBR: " + bundledJbr.getHomePath());
                } else {
                    LOG.warn("HotReload is configured to use bundled JBR but it was not found; "
                            + "keeping configured JDK");
                }
            }
            ParametersList vm = parameters.getVMParametersList();
            String existing = vm.getParametersString();
            if (existing == null || !existing.contains(AGENT_MARKER)) {
                Path agent = AgentJar.resolve();
                if (agent == null) {
                    return;
                }
                vm.add("-javaagent:" + agent.toAbsolutePath());
                String jdkPath = safeJdkPath(parameters);
                boolean isJbr = JbrSupport.isJetBrainsRuntime(jdkPath);
                if ("structure".equals(runMode)) {
                    if (isJbr) {
                        if (!vm.hasParameter(ENHANCED_FLAG)) {
                            vm.add(ENHANCED_FLAG);
                        }
                        if (!vm.hasParameter(TIERED_STOP_AT_LEVEL)) {
                            vm.add(TIERED_STOP_AT_LEVEL);
                        }
                    } else {
                        LOG.info("HotReload agent attached; JDK is not JetBrains Runtime, only method body changes "
                                + "are supported unless the JDK supports enhanced class redefinition: " + jdkPath);
                        notifyNonJbrOnce(configuration.getProject(), jdkPath);
                    }
                } else {
                    // method-body 模式：不追加增强参数，仅保留 javaagent/status-file/deps-dir
                    if (!isJbr) {
                        LOG.info("HotReload method-body mode: JDK is not JetBrains Runtime, "
                                + "only method body changes are supported: " + jdkPath);
                        notifyMethodBodyNonJbrOnce(configuration.getProject(), jdkPath);
                    }
                }
            }
            String jdkPathForFlags = safeJdkPath(parameters);
            boolean jbrForFlags = JbrSupport.isJetBrainsRuntime(jdkPathForFlags);
            appendRuntimeCompatibilityFlags(vm, jdkPathForFlags, jbrForFlags && "structure".equals(runMode));
            tryAddStatusFile(configuration, vm);
            tryAddDepsDir(configuration, vm);
        } catch (Throwable t) {
            LOG.warn("HotReload failed to inject javaagent: " + t, t);
        }
    }

    /**
     * 补齐 JBR 增强模式推荐参数（ReservedCodeCacheSize / UseCodeCacheFlushing），
     * 并在 JDK 24+ 上抑制 ByteBuddy 探测 sun.misc.Unsafe 触发的终端弃用警告。
     * 用户已显式配置的参数不覆盖。
     */
    private static void appendRuntimeCompatibilityFlags(ParametersList vm, String jdkPath, boolean jbrStructure) {
        if (jbrStructure) {
            if (!hasParameterPrefix(vm, RESERVED_CODECACHE_PREFIX)) {
                vm.add("-XX:ReservedCodeCacheSize=512m");
            }
            if (!hasParameterPrefix(vm, USE_CODECACHE_FLUSHING) && !hasParameterPrefix(vm, NO_CODECACHE_FLUSHING)) {
                vm.add(USE_CODECACHE_FLUSHING);
            }
        }
        if (javaMajorVersion(jdkPath) >= 24 && !hasParameterPrefix(vm, UNSAFE_MEMORY_ALLOW)) {
            vm.add(UNSAFE_MEMORY_ALLOW);
        }
    }

    private static boolean hasParameterPrefix(ParametersList vm, String prefix) {
        String lowerPrefix = prefix.toLowerCase(java.util.Locale.ROOT);
        for (String parameter : vm.getParameters()) {
            if (parameter != null && parameter.toLowerCase(java.util.Locale.ROOT).startsWith(lowerPrefix)) {
                return true;
            }
        }
        return false;
    }

    private static int javaMajorVersion(String jdkPath) {
        if (jdkPath == null || jdkPath.isBlank()) {
            return 0;
        }
        try {
            Path release = Path.of(jdkPath, "release");
            if (!Files.isRegularFile(release)) {
                return 0;
            }
            for (String line : Files.readAllLines(release)) {
                if (!line.startsWith("JAVA_VERSION=")) {
                    continue;
                }
                String value = line.substring("JAVA_VERSION=".length()).trim().replace("\"", "");
                if (value.startsWith("1.")) {
                    value = value.substring(2);
                }
                int end = 0;
                while (end < value.length() && Character.isDigit(value.charAt(end))) {
                    end++;
                }
                return end == 0 ? 0 : Integer.parseInt(value.substring(0, end));
            }
            return 0;
        } catch (Throwable t) {
            LOG.debug("HotReload cannot determine target JDK major version from " + jdkPath + ": " + t);
            return 0;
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
     * 解析并缓存 IDEA 自带 JBR 对应的 SDK 对象（不注册到全局 JDK 表，仅用于本次运行命令）。
     */
    private static Sdk bundledJbrSdk() {
        try {
            Path home = JbrSupport.bundledJbrPath();
            if (home == null) {
                return null;
            }
            String path = home.toString();
            Sdk cached = cachedBundledJbrSdk;
            if (cached != null && path.equals(cachedBundledJbrHome)) {
                return cached;
            }
            Sdk created = JavaSdk.getInstance().createJdk("HotReload Bundled JBR", path);
            if (created == null) {
                return null;
            }
            cachedBundledJbrHome = path;
            cachedBundledJbrSdk = created;
            return created;
        } catch (Throwable t) {
            LOG.warn("HotReload cannot prepare bundled JBR SDK: " + t, t);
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
                    + "（结构热更模式会自动追加 -XX:+AllowEnhancedClassRedefinition）。"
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

    /**
     * 方法体极速模式下非 JBR 提示：仅支持方法体重载，需结构热更请切到结构热更模式并使用 JBR。
     */
    private static void notifyMethodBodyNonJbrOnce(Project project, String jdkPath) {
        try {
            String key = projectKey(project) + "|" + (jdkPath == null ? "" : jdkPath);
            if (!NOTIFIED_METHOD_BODY_NON_JBR.add(key)) {
                return;
            }
            String content = "当前为方法体极速模式，仅支持方法体重载；"
                    + "需要结构热更（增删方法/字段、接口增删等）请切到结构热更模式并使用 JBR。"
                    + "结构热更模式会自动追加 -XX:+AllowEnhancedClassRedefinition 与 -XX:TieredStopAtLevel=1。";
            Notification notification = new Notification("HotReload", "方法体极速模式（非 JBR）",
                    content, NotificationType.WARNING);
            Notifications.Bus.notify(notification, project);
        } catch (Throwable t) {
            LOG.debug("HotReload cannot show method-body non-JBR notification: " + t);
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
