package lab.watt.hotreload.core.debug;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 轻量 SQL 执行监控：线程安全环形缓冲保留最近执行的 SQL（默认容量 200），供控制接口 {@code GET /sql} 查询。
 *
 * <p>{@link #record(String, long)} / {@link #snapshot()} / {@link #clear()} 等静态方法供 ByteBuddy Advice
 * 内联调用（必须是 public static）；实例 API（{@link #add} / {@link #records} / {@link #reset}）便于测试自定义容量。</p>
 *
 * <p>快照顺序固定为「新 → 旧」。SQL 文本会去除首尾空白并截断到 {@link #MAX_SQL_LENGTH} 字符，防止内存膨胀。</p>
 */
public final class SqlMonitor {

    /** 默认环形缓冲容量。 */
    public static final int DEFAULT_CAPACITY = 200;

    /** 单条 SQL 最大保留长度。 */
    public static final int MAX_SQL_LENGTH = 2000;

    private static final SqlMonitor GLOBAL = new SqlMonitor(DEFAULT_CAPACITY);

    /** 弱引用身份映射：PreparedStatement/Statement 实例 → 绑定 SQL，避免持有语句导致泄漏。 */
    private static final Map<Object, String> BOUND_SQL = Collections.synchronizedMap(new WeakHashMap<>());

    private final int capacity;
    private final ArrayDeque<Record> records;

    /**
     * 一条 SQL 执行记录。
     *
     * @param sql       截断后的 SQL 文本
     * @param elapsedMs 耗时（毫秒，浮点，保留 3 位小数）
     * @param time      记录时间戳（epoch 毫秒）
     */
    public record Record(String sql, double elapsedMs, long time) {
    }

    public SqlMonitor(int capacity) {
        this.capacity = Math.max(1, capacity);
        this.records = new ArrayDeque<>(this.capacity);
    }

    /**
     * 追加一条记录（新记录在前，超过容量时丢弃最旧记录）。
     */
    public synchronized void add(String sql, long elapsedNanos) {
        long nanos = Math.max(0L, elapsedNanos);
        double millis = Math.round(nanos / 1_000_000.0 * 1000.0) / 1000.0;
        records.addFirst(new Record(normalizeSql(sql), millis, System.currentTimeMillis()));
        while (records.size() > capacity) {
            records.removeLast();
        }
    }

    /**
     * 不可变快照，顺序新 → 旧。
     */
    public synchronized List<Record> records() {
        return List.copyOf(records);
    }

    public synchronized void reset() {
        records.clear();
    }

    public int getCapacity() {
        return capacity;
    }

    public synchronized int size() {
        return records.size();
    }

    /**
     * 记录一条 SQL 执行（供 Advice 调用）。
     */
    public static void record(String sql, long elapsedNanos) {
        GLOBAL.add(sql, elapsedNanos);
    }

    /**
     * 最近 SQL 记录快照（新 → 旧，不可变）。
     */
    public static List<Record> snapshot() {
        return GLOBAL.records();
    }

    /**
     * 清空最近 SQL 记录。
     */
    public static void clear() {
        GLOBAL.reset();
    }

    public static int capacity() {
        return GLOBAL.getCapacity();
    }

    /**
     * 把 SQL 绑定到 PreparedStatement/Statement 实例（弱引用），供无 SQL 参数的 execute* 复用。
     */
    public static void bindSql(Object statement, String sql) {
        if (statement == null) {
            return;
        }
        if (sql == null) {
            BOUND_SQL.remove(statement);
            return;
        }
        BOUND_SQL.put(statement, normalizeSql(sql));
    }

    /**
     * 取回绑定到语句实例的 SQL；未绑定返回 null。
     */
    public static String boundSql(Object statement) {
        if (statement == null) {
            return null;
        }
        return BOUND_SQL.get(statement);
    }

    /**
     * 解析一条 execute* 调用对应的 SQL：优先字符串参数，其次之前绑定的 SQL，再次 statement.toString()。
     * 供 Advice 调用。
     */
    public static String resolveSql(Object statement, Object[] args) {
        String sql = null;
        if (args != null) {
            for (Object arg : args) {
                if (arg instanceof String text) {
                    sql = text;
                    break;
                }
            }
        }
        if (sql == null) {
            sql = boundSql(statement);
        }
        if (sql == null && statement != null) {
            try {
                sql = String.valueOf(statement);
            } catch (Throwable ignored) {
                sql = null;
            }
        }
        return normalizeSql(sql);
    }

    private static String normalizeSql(String sql) {
        if (sql == null) {
            return "";
        }
        String trimmed = sql.trim();
        if (trimmed.length() > MAX_SQL_LENGTH) {
            return trimmed.substring(0, MAX_SQL_LENGTH) + "...";
        }
        return trimmed;
    }
}
