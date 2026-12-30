package lab.watt.hotreload.plugin.mybatisplus;

import lab.watt.hotreload.core.HotReloadLog;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.utility.JavaModule;

import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/**
 * 给 org.apache.ibatis.session.Configuration 构造器织入钩子，记录所有运行中的 MyBatis Configuration。
 */
final class MyBatisInstrumentation {

    private static boolean installed;

    private MyBatisInstrumentation() {
    }

    static synchronized void install(Instrumentation instrumentation) {
        if (installed) {
            return;
        }
        installed = true;
        try {
            new AgentBuilder.Default()
                    .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
                    .disableClassFormatChanges()
                    .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                    .type(ElementMatchers.named("org.apache.ibatis.session.Configuration"))
                    .transform(advise(ConfigurationConstructorAdvice.class, ElementMatchers.isConstructor()))
                    .installOn(instrumentation);
            HotReloadLog.info("[mybatis] instrumentation installed (Configuration constructor hook)");
        } catch (Throwable t) {
            HotReloadLog.warn("[mybatis] failed to install instrumentation: " + t, t);
        }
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

    public static class ConfigurationConstructorAdvice {

        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void onExit(@Advice.This Object configuration) {
            MyBatisConfigurations.register(configuration);
        }
    }
}