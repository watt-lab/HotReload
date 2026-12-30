package lab.watt.hotreload.plugin.ecosystem;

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
 * 用 ByteBuddy 给第三方序列化库织入轻量构造钩子，跟踪存活的 Gson / ObjectMapper 实例：
 * <ul>
 *     <li>{@code com.google.gson.Gson} 构造器出口 → {@link InstanceTracker#registerGson(Object)}</li>
 *     <li>{@code com.fasterxml.jackson.databind.ObjectMapper} 构造器出口 →
 *     {@link InstanceTracker#registerObjectMapper(Object)}</li>
 * </ul>
 *
 * <p>目标类不在 classpath 时 ByteBuddy 的类型匹配不会命中任何类，安全无害；
 * 织入失败只记录告警，不阻塞其它插件。</p>
 */
final class EcosystemInstrumentation {

    private static boolean installed;

    private EcosystemInstrumentation() {
    }

    static synchronized void install(Instrumentation instrumentation) {
        if (installed) {
            return;
        }
        if (instrumentation == null) {
            HotReloadLog.debug("[ecosystem] instrumentation unavailable, instance tracking hooks skipped");
            return;
        }
        installed = true;
        try {
            new AgentBuilder.Default()
                    .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
                    .disableClassFormatChanges()
                    .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                    .type(ElementMatchers.named("com.google.gson.Gson"))
                    .transform(advise(GsonAdvice.class, ElementMatchers.isConstructor()))
                    .type(ElementMatchers.named("com.fasterxml.jackson.databind.ObjectMapper"))
                    .transform(advise(ObjectMapperAdvice.class, ElementMatchers.isConstructor()))
                    // Jackson 3 使用 tools.jackson 包名，存在时同样跟踪（不存在时 matcher 不命中任何类）
                    .type(ElementMatchers.named("tools.jackson.databind.ObjectMapper"))
                    .transform(advise(ObjectMapperAdvice.class, ElementMatchers.isConstructor()))
                    .installOn(instrumentation);
            HotReloadLog.info("[ecosystem] instrumentation installed (Gson/ObjectMapper constructor hooks)");
        } catch (Throwable t) {
            HotReloadLog.warn("[ecosystem] failed to install instrumentation: " + t, t);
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
     * 对应 {@code com.google.gson.Gson} 构造器退出时。
     */
    public static class GsonAdvice {

        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void onExit(@Advice.This Object instance) {
            InstanceTracker.registerGson(instance);
        }
    }

    /**
     * 对应 {@code com.fasterxml.jackson.databind.ObjectMapper} 构造器退出时。
     */
    public static class ObjectMapperAdvice {

        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void onExit(@Advice.This Object instance) {
            InstanceTracker.registerObjectMapper(instance);
        }
    }
}
