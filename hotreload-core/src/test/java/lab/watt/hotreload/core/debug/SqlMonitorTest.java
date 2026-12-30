package lab.watt.hotreload.core.debug;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SqlMonitor 环形缓冲、静态门面、SQL 绑定弱映射与截断测试。
 */
class SqlMonitorTest {

    @BeforeEach
    @AfterEach
    void clearGlobal() {
        SqlMonitor.clear();
    }

    @Test
    void defaultGlobalCapacityAndRecordSnapshotOrder() {
        assertEquals(SqlMonitor.DEFAULT_CAPACITY, SqlMonitor.capacity());
        assertEquals(200, SqlMonitor.capacity());
        assertTrue(SqlMonitor.snapshot().isEmpty());

        SqlMonitor.record("  SELECT 1  ", 5_250_000L);
        SqlMonitor.record("SELECT 2", 1_000_000L);

        List<SqlMonitor.Record> snapshot = SqlMonitor.snapshot();
        assertEquals(2, snapshot.size());
        // 新 -> 旧
        assertEquals("SELECT 2", snapshot.get(0).sql());
        assertEquals(1.0, snapshot.get(0).elapsedMs(), 0.0001);
        assertTrue(snapshot.get(0).time() > 0L);
        assertEquals("SELECT 1", snapshot.get(1).sql());
        assertEquals(5.25, snapshot.get(1).elapsedMs(), 0.0001);

        // snapshot 不可变
        org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class,
                () -> snapshot.add(new SqlMonitor.Record("x", 1.0, 1L)));
    }

    @Test
    void globalRingBufferDropsOldestBeyondCapacity() {
        for (int i = 0; i < SqlMonitor.DEFAULT_CAPACITY + 5; i++) {
            SqlMonitor.record("SELECT " + i, 0L);
        }
        List<SqlMonitor.Record> snapshot = SqlMonitor.snapshot();
        assertEquals(SqlMonitor.DEFAULT_CAPACITY, snapshot.size());
        assertEquals("SELECT " + (SqlMonitor.DEFAULT_CAPACITY + 4), snapshot.get(0).sql());
        assertEquals("SELECT " + (SqlMonitor.DEFAULT_CAPACITY + 3), snapshot.get(1).sql());
        assertEquals("SELECT 5", snapshot.get(snapshot.size() - 1).sql());

        SqlMonitor.clear();
        assertTrue(SqlMonitor.snapshot().isEmpty());
    }

    @Test
    void customInstanceCapacityKeepsNewestFirst() {
        SqlMonitor monitor = new SqlMonitor(2);
        assertEquals(2, monitor.getCapacity());
        monitor.add("a", 1_000_000L);
        monitor.add("b", 2_000_000L);
        monitor.add("c", 3_000_000L);

        List<SqlMonitor.Record> records = monitor.records();
        assertEquals(2, monitor.size());
        assertEquals(2, records.size());
        assertEquals("c", records.get(0).sql());
        assertEquals("b", records.get(1).sql());
        monitor.reset();
        assertTrue(monitor.records().isEmpty());

        // 最小容量保护
        assertEquals(1, new SqlMonitor(0).getCapacity());
    }

    @Test
    void longSqlIsTruncatedAndNullBecomesEmpty() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < SqlMonitor.MAX_SQL_LENGTH + 50; i++) {
            sb.append('x');
        }
        SqlMonitor.record(sb.toString(), 0L);
        SqlMonitor.record(null, 0L);

        List<SqlMonitor.Record> snapshot = SqlMonitor.snapshot();
        assertEquals(2, snapshot.size());
        assertEquals("", snapshot.get(0).sql());
        String truncated = snapshot.get(1).sql();
        assertEquals(SqlMonitor.MAX_SQL_LENGTH + 3, truncated.length());
        assertTrue(truncated.endsWith("..."));
        assertTrue(truncated.startsWith("xxx"));
    }

    @Test
    void negativeElapsedIsClampedToZero() {
        SqlMonitor.record("SELECT 1", -123L);
        assertEquals(0.0, SqlMonitor.snapshot().get(0).elapsedMs(), 0.0001);
    }

    @Test
    void bindSqlAndResolveSqlPriority() {
        Object statement = new Object();
        assertNull(SqlMonitor.boundSql(null));
        assertNull(SqlMonitor.boundSql(statement));

        SqlMonitor.bindSql(statement, "  SELECT * FROM users  ");
        assertEquals("SELECT * FROM users", SqlMonitor.boundSql(statement));

        // 无参数 execute：使用绑定的 SQL
        assertEquals("SELECT * FROM users", SqlMonitor.resolveSql(statement, new Object[0]));
        // 字符串参数优先
        assertEquals("UPDATE users SET name = ?",
                SqlMonitor.resolveSql(statement, new Object[]{1, "UPDATE users SET name = ?", "ignored"}));
        // 解绑后回退 statement.toString()
        SqlMonitor.bindSql(statement, null);
        assertNull(SqlMonitor.boundSql(statement));
        String fallback = SqlMonitor.resolveSql(statement, null);
        assertEquals(statement.toString(), fallback);
        SqlMonitor.bindSql(null, "ignored");
    }
}
