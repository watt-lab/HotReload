package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Sa-Token 注解/配置热刷新钩子（包内私有）。
 *
 * <p><b>审计结论</b>（本地离线仓库 sa-token-core 1.45.0 与 1.38.0 源码逐类核对）：</p>
 * <ul>
 *     <li>1.38.0 中 {@code cn.dev33.satoken.strategy.SaStrategy} 的注解相关字段
 *     {@code getAnnotation} / {@code isAnnotationPresent} 均为函数式接口，默认实现直接委托
 *     {@code AnnotatedElement.getAnnotation(annotationClass)}，每次鉴权实时读取方法/类注解，
 *     Sa-Token 自身不保留以 {@code Class}/{@code Method} 为 key 的注解缓存；</li>
 *     <li>1.45.0 将注解策略集中到 {@code cn.dev33.satoken.strategy.SaAnnotationStrategy}：只持有
 *     {@code annotationHandlerMap}（注解类型 → {@code SaAnnotationHandlerInterface} 处理器单例）以及
 *     {@code checkMethodAnnotation} / {@code checkElementAnnotation} / {@code getAnnotation} 等函数式字段，
 *     {@code getAnnotation} 仍直接调用 {@code element.getAnnotation(annotationClass)}，没有方法注解或元数据缓存；
 *     注解处理器（{@code SaCheckPermissionHandler} 等）只读取传入注解实例的属性；</li>
 *     <li>{@code SaManager} 中的静态字段是配置对象、{@code StpLogic} 映射及各类模板单例，与类重定义后的注解可见性无关。</li>
 * </ul>
 *
 * <p>因此 {@code @SaCheckPermission} / {@code @SaCheckRole} 等注解改动在类重定义后即可由 JVM 新的类元数据直接生效，
 * 配合既有 Spring Bean 刷新（拦截器/切面若持有用户 Bean 实例会由 {@code SpringBeanRefresher} 重建）即可，
 * 无需清理 Sa-Token 内部缓存；{@code sa-token.*} 配置项走现有 Spring 配置刷新链路
 * （{@code @ConfigurationProperties} 绑定重建配置 Bean），本类不改动 Sa-Token 状态。</p>
 *
 * <p>本类保留 {@link #refreshForClasses(Collection)} 入口作为可选 no-op：带类存在守卫与 debug 日志，
 * Sa-Token 不在 classpath 时安全跳过；若未来版本在 sa-token-core 中增加方法注解缓存，可在此按类名反射清理。
 * 所有异常均被隔离，不向调用方抛出。</p>
 */
final class SpringSaTokenRefresher {

    private static final String SA_ANNOTATION_STRATEGY = "cn.dev33.satoken.strategy.SaAnnotationStrategy";
    private static final String SA_STRATEGY = "cn.dev33.satoken.strategy.SaStrategy";

    private SpringSaTokenRefresher() {
    }

    /**
     * 对被重定义的类执行 Sa-Token 刷新钩子：当前版本无框架级注解缓存，记录 debug 后直接返回。
     */
    static void refreshForClasses(Collection<Class<?>> classes) {
        if (classes == null || classes.isEmpty()) {
            return;
        }
        List<Class<?>> targets = new ArrayList<>();
        for (Class<?> cls : classes) {
            if (cls != null) {
                targets.add(cls);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        try {
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            if (loader == null) {
                loader = SpringSaTokenRefresher.class.getClassLoader();
            }
            Class<?> annotationStrategy = loadClass(SA_ANNOTATION_STRATEGY, loader);
            Class<?> strategy = loadClass(SA_STRATEGY, loader);
            if (annotationStrategy == null && strategy == null) {
                HotReloadLog.debug("[spring] sa-token is not on the classpath, skip sa-token refresh");
                return;
            }
            // 审计结论：sa-token-core 1.38 / 1.45 无类/方法注解缓存，无需反射清理
            HotReloadLog.debug("[spring] sa-token annotation refresh: no framework-side cache to clear; "
                    + "class redefinition + Spring bean refresh cover " + targets.size() + " redefined class(es)");
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] sa-token refresh failed: " + t, t);
        }
    }

    private static Class<?> loadClass(String name, ClassLoader loader) {
        try {
            return Class.forName(name, false, loader);
        } catch (Throwable notPresent) {
            return null;
        }
    }
}
