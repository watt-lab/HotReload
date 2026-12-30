package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.api.ReloadPlugin;
import lab.watt.hotreload.core.HotReloadLog;

/**
 * SQL 监控插件（name: {@code sql-monitor}）：初始化时通过 ByteBuddy 给 JDBC 驱动织入轻量钩子，
 * 把最近执行的 SQL 与耗时记录到 {@code lab.watt.hotreload.core.debug.SqlMonitor}，供控制接口
 * {@code GET /sql} 查询。安装失败只告警，不影响其它插件。
 */
public final class SqlMonitorPlugin implements ReloadPlugin {

    @Override
    public String name() {
        return "sql-monitor";
    }

    @Override
    public void init(PluginEnvironment environment) {
        try {
            SqlMonitorInstrumentation.install(environment == null ? null : environment.instrumentation());
        } catch (Throwable t) {
            HotReloadLog.warn("[sql-monitor] SQL monitoring installation failed: " + t, t);
        }
    }
}
