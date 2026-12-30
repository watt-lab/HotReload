package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.api.ClassesRedefinedEvent;
import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.api.ReloadPlugin;
import lab.watt.hotreload.api.ResourceChangedEvent;
import lab.watt.hotreload.core.HotReloadLog;

/**
 * 生态热重载插件：
 * <ul>
 *     <li>资源变更：Logback / Log4j2 配置文件变更时重载日志配置（{@link LoggingConfigRefresher}）</li>
 *     <li>资源变更：模板文件（{@code .html}/{@code .htm}/{@code .ftl}）变更时清理 Thymeleaf / FreeMarker
 *     模板缓存（{@link TemplateCacheRefresher}）</li>
 *     <li>类重定义：清理 Jackson / Fastjson2 / Gson / HuTool / EasyExcel 元数据缓存
 *     （{@link ThirdPartyCacheRefresher}）</li>
 *     <li>初始化：安装 ByteBuddy 构造钩子跟踪存活 Gson / ObjectMapper 实例
 *     （{@link EcosystemInstrumentation}）</li>
 * </ul>
 *
 * <p>所有目标库都通过类存在守卫访问；应用未引入某库时对应能力安全跳过，插件本身保持启用。</p>
 */
public final class EcosystemReloadPlugin implements ReloadPlugin {

    private volatile boolean active;

    @Override
    public String name() {
        return "ecosystem";
    }

    @Override
    public void init(PluginEnvironment environment) {
        active = false;
        try {
            EcosystemInstrumentation.install(environment == null ? null : environment.instrumentation());
        } catch (Throwable t) {
            HotReloadLog.warn("[ecosystem] instrumentation installation failed: " + t, t);
        }
        active = true;
    }

    @Override
    public void onClassesRedefined(ClassesRedefinedEvent event) {
        if (!active || event == null) {
            return;
        }
        try {
            ThirdPartyCacheRefresher.refreshForClasses(event.classes());
        } catch (Throwable t) {
            HotReloadLog.warn("[ecosystem] third-party cache refresh failed: " + t, t);
        }
        try {
            FrameworkAdapters.refreshForClasses(event.classes());
        } catch (Throwable t) {
            HotReloadLog.warn("[ecosystem] framework adapter refresh failed: " + t, t);
        }
    }

    @Override
    public void onResourceChanged(ResourceChangedEvent event) {
        if (!active || event == null) {
            return;
        }
        try {
            LoggingConfigRefresher.refresh(event.paths());
        } catch (Throwable t) {
            HotReloadLog.warn("[ecosystem] logging configuration refresh failed: " + t, t);
        }
        try {
            TemplateCacheRefresher.refresh(event.paths());
        } catch (Throwable t) {
            HotReloadLog.warn("[ecosystem] template cache refresh failed: " + t, t);
        }
        try {
            FrameworkAdapters.onResourceChanged(event.paths());
        } catch (Throwable t) {
            HotReloadLog.warn("[ecosystem] framework adapter resource refresh failed: " + t, t);
        }
    }
}
