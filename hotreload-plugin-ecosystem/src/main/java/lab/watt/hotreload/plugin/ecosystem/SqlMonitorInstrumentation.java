package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.core.HotReloadLog;
import lab.watt.hotreload.core.debug.SqlMonitor;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.implementation.bytecode.assign.Assigner;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.utility.JavaModule;

import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.sql.Connection;
import java.sql.Statement;

/**
 * 用 ByteBuddy 给 JDBC 驱动实现织入轻量 SQL 监控钩子：
 * <ul>
 *     <li>{@code java.sql.Connection} 子类的 {@code prepareStatement(String...)} / {@code prepareCall(String...)}
 *     出口 → {@link SqlMonitor#bindSql(Object, String)} 把 SQL 绑定到返回的语句实例</li>
 *     <li>{@code java.sql.Statement} 子类的 {@code execute*} 方法入口/出口 → 记录耗时与 SQL
 *     （优先字符串参数，其次绑定的 SQL，再次 {@code statement.toString()}）到 {@link SqlMonitor}</li>
 * </ul>
 *
 * <p>目标类型来自 JDK 的 {@code java.sql} 接口，总是存在；匹配不到驱动实现类时安全无副作用。
 * 织入失败只记录告警，不影响其它插件。</p>
 */
final class SqlMonitorInstrumentation {

    private static boolean installed;

    private SqlMonitorInstrumentation() {
    }

    static synchronized void install(Instrumentation instrumentation) {
        if (installed) {
            return;
        }
        if (instrumentation == null) {
            HotReloadLog.debug("[sql-monitor] instrumentation unavailable, SQL monitoring hooks skipped");
            return;
        }
        installed = true;
        try {
            ElementMatcher.Junction<MethodDescription> prepareMatcher =
                    ElementMatchers.<MethodDescription>named("prepareStatement")
                            .or(ElementMatchers.named("prepareCall"))
                            .and(ElementMatchers.takesArgument(0, String.class))
                            .and(ElementMatchers.not(ElementMatchers.isAbstract()))
                            .and(ElementMatchers.not(ElementMatchers.isNative()));
            ElementMatcher.Junction<MethodDescription> executeMatcher =
                    ElementMatchers.<MethodDescription>named("execute")
                            .or(ElementMatchers.named("executeQuery"))
                            .or(ElementMatchers.named("executeUpdate"))
                            .or(ElementMatchers.named("executeBatch"))
                            .or(ElementMatchers.named("executeLargeUpdate"))
                            .or(ElementMatchers.named("executeLargeBatch"))
                            .and(ElementMatchers.not(ElementMatchers.isAbstract()))
                            .and(ElementMatchers.not(ElementMatchers.isNative()))
                            .and(ElementMatchers.not(ElementMatchers.isStatic()));

            new AgentBuilder.Default()
                    .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
                    .disableClassFormatChanges()
                    .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                    .type(connectionType())
                    .transform(advise(PrepareAdvice.class, prepareMatcher))
                    .type(statementType())
                    .transform(advise(ExecuteAdvice.class, executeMatcher))
                    .installOn(instrumentation);
            HotReloadLog.info("[sql-monitor] instrumentation installed (JDBC prepare/execute hooks)");
        } catch (Throwable t) {
            HotReloadLog.warn("[sql-monitor] failed to install instrumentation: " + t, t);
        }
    }

    private static ElementMatcher.Junction<TypeDescription> connectionType() {
        return ElementMatchers.isSubTypeOf(Connection.class)
                .and(ElementMatchers.<TypeDescription>not(ElementMatchers.<TypeDescription>isInterface()));
    }

    private static ElementMatcher.Junction<TypeDescription> statementType() {
        return ElementMatchers.isSubTypeOf(Statement.class)
                .and(ElementMatchers.<TypeDescription>not(ElementMatchers.<TypeDescription>isInterface()));
    }

    private static AgentBuilder.Transformer advise(Class<?> advice, ElementMatcher<? super MethodDescription> matcher) {
        return new AgentBuilder.Transformer() {
            @Override
            public DynamicType.Builder<?> transform(DynamicType.Builder<?> builder,
                                                    TypeDescription typeDescription,
                                                    ClassLoader classLoader,
                                                    JavaModule module,
                                                    ProtectionDomain protectionDomain) {
                return builder.visit(Advice.to(advice).on(matcher));
            }
        };
    }

    /**
     * 对应 {@code Connection.prepareStatement(String...)} / {@code prepareCall(String...)} 退出时。
     */
    public static class PrepareAdvice {

        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void onExit(@Advice.Argument(0) String sql,
                                  @Advice.Return(typing = Assigner.Typing.DYNAMIC) Object statement) {
            SqlMonitor.bindSql(statement, sql);
        }
    }

    /**
     * 对应 {@code Statement.execute*} 入口/出口。
     */
    public static class ExecuteAdvice {

        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static long onEnter() {
            return System.nanoTime();
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void onExit(@Advice.Enter long startNanos,
                                  @Advice.This Object statement,
                                  @Advice.AllArguments(typing = Assigner.Typing.DYNAMIC) Object[] args) {
            long elapsed = System.nanoTime() - startNanos;
            SqlMonitor.record(SqlMonitor.resolveSql(statement, args), elapsed);
        }
    }
}
