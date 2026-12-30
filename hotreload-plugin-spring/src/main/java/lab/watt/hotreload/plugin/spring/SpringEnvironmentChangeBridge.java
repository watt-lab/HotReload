package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 配置中心（Nacos / Apollo 等）变更联动桥。
 *
 * <p>Nacos、Apollo 的 Spring Cloud 集成在配置变更、Environment 属性源更新后都会发布
 * {@code org.springframework.cloud.context.environment.EnvironmentChangeEvent}（携带变更键
 * {@code getKeys()}）；事件发布点在 Spring Cloud Context / Alibaba / Apollo 各自模块里，编译期不依赖
 * 它们，这里通过反射读取事件的 {@code getKeys()}。收到变更键后交给
 * {@link SpringConfigRefresher#refreshForChangedKeys(Collection)} 重建绑定这些键的
 * {@code @Value} / {@code @ConfigurationProperties} Bean（复用本地配置文件刷新同一套判定逻辑）。</p>
 *
 * <p>安装：{@link #install(Object)} 为每个活跃上下文安装一个监听所有事件的
 * {@link ApplicationListener}；按上下文对象身份去重，重复安装幂等；失败隔离（只记日志不抛出）。
 * 未携带 {@code getKeys()} 或键集合为空的事件（例如不带键的 {@code RefreshEvent}、普通上下文事件）
 * 直接跳过：{@code RefreshEvent} 在 Spring Cloud 中由 {@code RefreshEventListener} →
 * {@code ContextRefresher} 更新 Environment 后再发布带键的 {@code EnvironmentChangeEvent}，
 * 本桥只处理带键事件。</p>
 *
 * <p>限制：假设调用方（配置中心监听器）已把新值写入 Environment 后再发布事件；若同一事件被多个上下文
 * 各自发布，绑定这些键的 Bean 会被重建多次（结果幂等，仅多一次销毁/重建）。</p>
 */
public final class SpringEnvironmentChangeBridge {

    /** 已安装监听器的上下文（按对象身份去重；弱引用避免上下文关闭后泄漏）。 */
    private static final Set<ConfigurableApplicationContext> INSTALLED =
            Collections.newSetFromMap(new WeakHashMap<>());

    private SpringEnvironmentChangeBridge() {
    }

    /**
     * 为上下文安装配置变更监听器（幂等，失败隔离）。
     *
     * <p>注意：由 {@link SpringContextRegistry#registerContext(Object)} 调用，保持 public。</p>
     *
     * @param context Spring 应用上下文（非 {@link ConfigurableApplicationContext} 或 null 时 no-op）
     */
    public static void install(Object context) {
        if (!(context instanceof ConfigurableApplicationContext applicationContext)) {
            return;
        }
        synchronized (INSTALLED) {
            if (!INSTALLED.add(applicationContext)) {
                return;
            }
        }
        try {
            applicationContext.addApplicationListener(new EnvironmentChangeListener(applicationContext));
            HotReloadLog.debug("[spring] config change listener installed in "
                    + SpringFieldSupport.safeName(applicationContext));
        } catch (Throwable t) {
            synchronized (INSTALLED) {
                INSTALLED.remove(applicationContext);
            }
            HotReloadLog.debug("[spring] cannot install config change listener in "
                    + SpringFieldSupport.safeName(applicationContext) + ": " + t);
        }
    }

    /**
     * 处理一个事件：带变更键（{@code getKeys()} 返回字符串集合）时按这些键重建受影响的配置 Bean。
     * 任何异常都只记日志，不影响事件发布方。
     */
    static void handleEvent(Object event) {
        if (event == null) {
            return;
        }
        try {
            Set<String> keys = extractKeys(event);
            if (keys == null) {
                return;
            }
            if (keys.isEmpty()) {
                return;
            }
            SpringConfigRefresher.refreshForChangedKeys(keys);
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] config change event handling failed for "
                    + event.getClass().getName() + ": " + t, t);
        }
    }

    /**
     * 从事件反射取 {@code getKeys()}（{@code EnvironmentChangeEvent} 等带键事件），
     * 不存在或返回值不是字符串集合时返回 null。
     */
    private static Set<String> extractKeys(Object event) {
        Method getKeys = SpringFieldSupport.findMethod(event.getClass(), "getKeys");
        if (getKeys == null || getKeys.getParameterCount() != 0) {
            return null;
        }
        Object value = SpringFieldSupport.invokeForValue(event, getKeys);
        if (!(value instanceof Collection<?> collection)) {
            return null;
        }
        Set<String> keys = new LinkedHashSet<>();
        for (Object item : collection) {
            if (item instanceof String key && !key.isBlank()) {
                keys.add(key.trim());
            }
        }
        return keys;
    }

    private static final class EnvironmentChangeListener implements ApplicationListener<ApplicationEvent> {

        private final ConfigurableApplicationContext context;

        private EnvironmentChangeListener(ConfigurableApplicationContext context) {
            this.context = context;
        }

        @Override
        public void onApplicationEvent(ApplicationEvent event) {
            try {
                handleEvent(event);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] config change listener failed in "
                        + SpringFieldSupport.safeName(context) + ": " + t, t);
            }
        }
    }
}
