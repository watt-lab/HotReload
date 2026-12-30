package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.support.AbstractBeanFactory;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Spring AOP JDK 动态代理 Bean 的可刷新包装：
 * <ul>
 *     <li>用 {@link Proxy#isProxyClass(Class)} 识别 JDK 代理，且只包装 InvocationHandler 为
 *         {@code org.springframework.aop.framework.JdkDynamicAopProxy} 的 Spring AOP 代理，
 *         其它库的 JDK 代理保持原样；</li>
 *     <li>单例按 BeanFactory + 规范化 Bean 名只保留一个包装代理；Bean 重建后原地更新其目标，
 *         应用方已持有的旧引用继续调用新 Bean，{@code getBean} 前后返回同一个包装对象；</li>
 *     <li>包装代理实现 {@code org.springframework.core.InfrastructureProxy}（存在时），
 *         {@code getWrappedObject()} 在目标不是 InfrastructureProxy 时返回稳定的 handler，
 *         保证事务资源 key 跨重载不变；{@code equals} 与其它包装代理按内部真实 Bean 比较。</li>
 * </ul>
 *
 * <p>注意：被 {@link SpringInstrumentation} 内联到 Spring 类里的 Advice 会调用 {@link #wrap}，
 * 因此类与方法必须是 public。</p>
 */
public final class SpringAopProxyWrapper {

    private static final String JDK_AOP_PROXY_HANDLER =
            "org.springframework.aop.framework.JdkDynamicAopProxy";
    private static final String INFRASTRUCTURE_PROXY =
            "org.springframework.core.InfrastructureProxy";

    /**
     * BeanFactory -> 单例 Bean 名 -> 包装代理弱引用。
     */
    private static final Map<Object, Map<String, Reference<Object>>> SINGLETON_PROXIES =
            Collections.synchronizedMap(new WeakHashMap<>());

    private SpringAopProxyWrapper() {
    }

    /**
     * 包装返回的 Bean：仅 Spring AOP JDK 代理会被包装；单例复用已有包装并更新目标。
     * 任何异常都退回原 Bean，不影响 Bean 获取流程。
     */
    public static Object wrap(Object beanFactory, String name, Object bean) {
        try {
            if (!isSpringAopJdkProxy(bean)) {
                return bean;
            }
            if (name == null || BeanFactoryUtils.isFactoryDereference(name)) {
                return newWrapper(bean);
            }
            Object owner = beanFactory;
            String canonicalName = name;
            while (owner instanceof AbstractBeanFactory beanFactoryImpl) {
                canonicalName = beanFactoryImpl.canonicalName(canonicalName);
                if (beanFactoryImpl.containsLocalBean(canonicalName)) {
                    break;
                }
                owner = beanFactoryImpl.getParentBeanFactory();
            }
            if (!(owner instanceof AbstractBeanFactory beanFactoryImpl)
                    || !beanFactoryImpl.isSingleton(canonicalName)) {
                // 原型或自定义作用域：每次返回独立包装
                return newWrapper(bean);
            }
            Map<String, Reference<Object>> proxies =
                    SINGLETON_PROXIES.computeIfAbsent(owner, key -> new HashMap<>());
            synchronized (proxies) {
                Reference<Object> reference = proxies.get(canonicalName);
                Object proxy = reference == null ? null : reference.get();
                if (proxy != null && compatible(proxy, bean)) {
                    ((HotReloadInvocationHandler) Proxy.getInvocationHandler(proxy)).setTarget(bean);
                    return proxy;
                }
                // 首次创建，或 Bean 的接口集合发生变化：重建包装代理
                proxy = newWrapper(bean);
                proxies.put(canonicalName, new WeakReference<>(proxy));
                return proxy;
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot wrap JDK AOP proxy bean '" + name + "': " + t);
            return bean;
        }
    }

    /**
     * 是否 Spring AOP 创建的 JDK 动态代理。
     */
    static boolean isSpringAopJdkProxy(Object bean) {
        if (bean == null || !Proxy.isProxyClass(bean.getClass())) {
            return false;
        }
        InvocationHandler handler = Proxy.getInvocationHandler(bean);
        return handler != null && JDK_AOP_PROXY_HANDLER.equals(handler.getClass().getName());
    }

    private static boolean compatible(Object proxy, Object bean) {
        return Arrays.asList(proxy.getClass().getInterfaces())
                .containsAll(Arrays.asList(bean.getClass().getInterfaces()));
    }

    private static Object newWrapper(Object bean) {
        Set<Class<?>> interfaces = new LinkedHashSet<>(Arrays.asList(bean.getClass().getInterfaces()));
        Class<?> infrastructureProxy = findInfrastructureProxy(bean.getClass().getClassLoader());
        if (infrastructureProxy != null) {
            interfaces.add(infrastructureProxy);
        }
        return Proxy.newProxyInstance(bean.getClass().getClassLoader(),
                interfaces.toArray(new Class<?>[0]), new HotReloadInvocationHandler(bean));
    }

    private static Class<?> findInfrastructureProxy(ClassLoader classLoader) {
        try {
            return Class.forName(INFRASTRUCTURE_PROXY, false, classLoader);
        } catch (Throwable notPresent) {
            return null;
        }
    }

    private static Object unwrap(Object candidate) {
        if (candidate != null && Proxy.isProxyClass(candidate.getClass())) {
            InvocationHandler handler = Proxy.getInvocationHandler(candidate);
            if (handler instanceof HotReloadInvocationHandler reloadHandler) {
                return reloadHandler.currentTarget();
            }
        }
        return candidate;
    }

    private static boolean implementsNamedInterface(Class<?> type, String interfaceName) {
        if (type == null) {
            return false;
        }
        for (Class<?> iface : type.getInterfaces()) {
            if (interfaceName.equals(iface.getName()) || implementsNamedInterface(iface, interfaceName)) {
                return true;
            }
        }
        return implementsNamedInterface(type.getSuperclass(), interfaceName);
    }

    /**
     * 可刷新代理的调用处理器：持有当前最新 Bean，支持原地替换目标。
     */
    static final class HotReloadInvocationHandler implements InvocationHandler {

        private volatile Object target;
        private final boolean targetIsInfrastructureProxy;

        HotReloadInvocationHandler(Object target) {
            this.target = target;
            this.targetIsInfrastructureProxy = implementsNamedInterface(target.getClass(), INFRASTRUCTURE_PROXY);
        }

        void setTarget(Object target) {
            this.target = target;
        }

        Object currentTarget() {
            return target;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            Class<?> declaringClass = method.getDeclaringClass();
            if (declaringClass == Object.class && "equals".equals(method.getName())
                    && args != null && args.length == 1) {
                if (proxy == args[0]) {
                    return true;
                }
                return invokeTarget(target, method, new Object[]{unwrap(args[0])});
            }
            if (INFRASTRUCTURE_PROXY.equals(declaringClass.getName())
                    && "getWrappedObject".equals(method.getName())
                    && !targetIsInfrastructureProxy) {
                // 返回稳定 handler 作为事务资源 key，避免 Bean 重建后丢失绑定资源
                return this;
            }
            return invokeTarget(target, method, args);
        }

        private static Object invokeTarget(Object target, Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getTargetException() != null ? e.getTargetException() : e;
            }
        }
    }
}
