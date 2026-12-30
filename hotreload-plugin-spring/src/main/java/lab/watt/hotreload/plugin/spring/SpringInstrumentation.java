package lab.watt.hotreload.plugin.spring;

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
 * 用 ByteBuddy 给 Spring 关键类织入轻量钩子，记录 ApplicationContext 与组件扫描包。
 */
final class SpringInstrumentation {

    private static boolean installed;

    private SpringInstrumentation() {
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
                    .type(ElementMatchers.named("org.springframework.context.support.AbstractApplicationContext"))
                    .transform(advise(RefreshAdvice.class,
                            ElementMatchers.named("refresh").and(ElementMatchers.takesArguments(0))))
                    .type(ElementMatchers.named("org.springframework.context.annotation.ClassPathBeanDefinitionScanner"))
                    .transform(advise(DoScanAdvice.class,
                            ElementMatchers.named("doScan").and(ElementMatchers.takesArguments(String[].class))))
                    .installOn(instrumentation);
            HotReloadLog.info("[spring] instrumentation installed (ApplicationContext refresh, component scan hooks)");
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] failed to install instrumentation: " + t, t);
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

    /**
     * 对应 org.springframework.context.support.AbstractApplicationContext#refresh() 退出时。
     */
    public static class RefreshAdvice {

        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void onExit(@Advice.This Object context) {
            SpringContextRegistry.registerContext(context);
        }
    }

    /**
     * 对应 org.springframework.context.annotation.ClassPathBeanDefinitionScanner#doScan(String...) 入口。
     */
    public static class DoScanAdvice {

        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void onEnter(@Advice.Argument(0) String[] basePackages) {
            SpringContextRegistry.registerScanPackages(basePackages);
        }
    }
}