package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.api.PluginEnvironment;
import lab.watt.hotreload.api.ReloadPlugin;
import lab.watt.hotreload.core.debug.SqlMonitor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SQL 监控插件测试：ServiceLoader 发现、空环境初始化安全、Advice 钩子记录与 SQL 绑定优先级。
 */
class SqlMonitorPluginTest {

    @AfterEach
    void clearMonitor() {
        SqlMonitor.clear();
    }

    @Test
    void serviceLoaderDiscoversSqlMonitorPlugin() {
        ServiceLoader<ReloadPlugin> loader = ServiceLoader.load(
                ReloadPlugin.class, ReloadPlugin.class.getClassLoader());
        List<ReloadPlugin> plugins = new ArrayList<>();
        for (ReloadPlugin plugin : loader) {
            plugins.add(plugin);
        }
        SqlMonitorPlugin found = null;
        for (ReloadPlugin plugin : plugins) {
            if (plugin instanceof SqlMonitorPlugin sqlMonitor) {
                found = sqlMonitor;
            }
        }
        assertNotNull(found, "SqlMonitorPlugin must be registered in META-INF/services");
        assertEquals("sql-monitor", found.name());
        // 既有生态插件仍被正常发现（追加注册不破坏原有行）
        assertTrue(plugins.stream().anyMatch(p -> p instanceof EcosystemReloadPlugin));
    }

    @Test
    void pluginInitializesSafelyWithNullEnvironment() {
        SqlMonitorPlugin plugin = new SqlMonitorPlugin();
        assertEquals("sql-monitor", plugin.name());
        assertDoesNotThrow(() -> plugin.init(null));
        assertDoesNotThrow(() -> plugin.init(new PluginEnvironment(null, List.of(), Map.of())));
        assertDoesNotThrow(() -> plugin.init(new PluginEnvironment(null, List.of(), Map.of())));
        assertDoesNotThrow(() -> SqlMonitorInstrumentation.install(null));
    }

    @Test
    void prepareAndExecuteAdviceRecordSqlWithBindingFallback() {
        SqlMonitor.clear();
        Object statement = new Object();

        // prepareStatement(String) 钩子绑定 SQL
        SqlMonitorInstrumentation.PrepareAdvice.onExit("SELECT * FROM users WHERE id = ?", statement);
        assertEquals("SELECT * FROM users WHERE id = ?", SqlMonitor.boundSql(statement));

        // 无字符串参数的 execute*：使用绑定的 SQL
        long start = System.nanoTime() - 5_000_000L;
        SqlMonitorInstrumentation.ExecuteAdvice.onExit(start, statement, new Object[0]);
        List<SqlMonitor.Record> records = SqlMonitor.snapshot();
        assertEquals(1, records.size());
        assertEquals("SELECT * FROM users WHERE id = ?", records.get(0).sql());
        assertTrue(records.get(0).elapsedMs() >= 4.5, "耗时应至少约 5ms: " + records.get(0).elapsedMs());
        assertTrue(records.get(0).time() > 0L);

        // 带字符串参数的 execute(String)：字符串参数优先于绑定 SQL
        SqlMonitorInstrumentation.ExecuteAdvice.onExit(start, statement,
                new Object[]{1, "UPDATE users SET name = ? WHERE id = ?"});
        records = SqlMonitor.snapshot();
        assertEquals(2, records.size());
        assertEquals("UPDATE users SET name = ? WHERE id = ?", records.get(0).sql());
        assertEquals("SELECT * FROM users WHERE id = ?", records.get(1).sql());

        // 未绑定语句：回退 statement.toString()
        Object unbound = new Object();
        SqlMonitorInstrumentation.ExecuteAdvice.onExit(start, unbound, new Object[]{});
        assertEquals(unbound.toString(), SqlMonitor.snapshot().get(0).sql());

        // OnMethodEnter 返回起始纳秒时间戳
        long enter = SqlMonitorInstrumentation.ExecuteAdvice.onEnter();
        assertTrue(enter > 0L);
    }
}
