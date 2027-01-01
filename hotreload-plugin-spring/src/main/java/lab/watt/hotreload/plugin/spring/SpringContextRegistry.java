package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 记录运行中的应用上下文与组件扫描包（由 {@link SpringInstrumentation} 的钩子写入）。
 *
 * <p>注意：被 Advice 内联调用的方法必须是 public（内联到其它包的 Spring 类里，包级私有会触发 IllegalAccessError）。</p>
 */
public final class SpringContextRegistry {

    private static final Set<ConfigurableApplicationContext> CONTEXTS = ConcurrentHashMap.newKeySet();
    private static final Set<String> SCAN_PACKAGES = ConcurrentHashMap.newKeySet();

    private SpringContextRegistry() {
    }

    public static void registerContext(Object candidate) {
        if (!(candidate instanceof ConfigurableApplicationContext context)) {
            return;
        }
        try {
            if (CONTEXTS.add(context)) {
                HotReloadLog.info("[spring] application context registered: " + context.getDisplayName());
                try {
                    SpringHibernateRefresher.captureBaselines(context);
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] Hibernate entity baseline capture skipped: " + t);
                }
            }
            // 配置中心（Nacos/Apollo）变更联动：监听 EnvironmentChangeEvent 等带变更键的事件（幂等、失败隔离）
            SpringEnvironmentChangeBridge.install(context);
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] cannot register context: " + t);
        }
    }

    /** Discovers an existing web context on its first request after a dynamic attach. */
    public static synchronized void registerDispatcher(Object dispatcher) {
        try {
            Object candidate = dispatcher.getClass().getMethod("getWebApplicationContext").invoke(dispatcher);
            if (candidate instanceof ConfigurableApplicationContext context && !CONTEXTS.contains(context)) {
                if (SpringMvcRouteRefresher.captureExistingRoutes(context)) {
                    registerContext(context);
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot discover dispatcher context: " + t);
        }
    }

    public static void registerScanPackages(String[] basePackages) {
        if (basePackages == null) {
            return;
        }
        for (String basePackage : basePackages) {
            if (basePackage != null && !basePackage.isBlank()) {
                SCAN_PACKAGES.add(basePackage);
            }
        }
    }

    /** 返回当前仍处于活跃状态的 Spring 应用上下文（只读快照），供其它插件安全遍历。 */
    public static List<ConfigurableApplicationContext> getActiveContexts() {
        return activeContexts();
    }

    static List<ConfigurableApplicationContext> activeContexts() {
        List<ConfigurableApplicationContext> active = new ArrayList<>();
        for (ConfigurableApplicationContext context : CONTEXTS) {
            try {
                if (context.isActive()) {
                    active.add(context);
                } else {
                    CONTEXTS.remove(context);
                }
            } catch (Throwable ignored) {
                CONTEXTS.remove(context);
            }
        }
        return active;
    }

    static boolean isInScannedPackage(String className) {
        if (SCAN_PACKAGES.isEmpty()) {
            // 没记录到扫描包（可能启动早于插件初始化），不阻塞注册，交给注解判断
            return true;
        }
        for (String basePackage : SCAN_PACKAGES) {
            if (className.startsWith(basePackage + ".")) {
                return true;
            }
        }
        return false;
    }
}
