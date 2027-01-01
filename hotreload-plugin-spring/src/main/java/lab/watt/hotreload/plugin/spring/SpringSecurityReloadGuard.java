package lab.watt.hotreload.plugin.spring;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanExpressionContext;
import org.springframework.beans.factory.config.BeanExpressionResolver;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.config.DependencyDescriptor;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;
import org.springframework.beans.factory.support.GenericBeanDefinition;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.core.annotation.Order;
import org.springframework.core.annotation.OrderUtils;
import org.springframework.cglib.proxy.Enhancer;
import org.springframework.util.ClassUtils;
import lab.watt.hotreload.core.HotReloadLog;

/**
 * 安全配置类变化后，全量重建 Spring Security 过滤链并原地替换 FilterChainProxy 的链列表
 * （支持链定义增删、顺序变化、自定义排序器与其它 Bean 共存的配置类）。
 */
final class SpringSecurityReloadGuard {
    private static final String CHAIN = "org.springframework.security.web.SecurityFilterChain";
    private static final String BEAN = "org.springframework.context.annotation.Bean";

    private SpringSecurityReloadGuard() { }

    static boolean hasFilterChainBean(Class<?> type) {
        if (type == null) return false;
        try {
            Class<?> chainType = Class.forName(CHAIN, false, type.getClassLoader());
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                for (Method method : current.getDeclaredMethods()) {
                    if (chainType.isAssignableFrom(method.getReturnType())
                            && SpringAnnotations.hasAnnotation(method.getAnnotations(), BEAN, 0)) {
                        return true;
                    }
                }
            }
        } catch (ClassNotFoundException ignored) {
            // Spring Security is optional.
        }
        return false;
    }

    static boolean hasExistingFilterChainBean(ConfigurableListableBeanFactory factory, String configName, Class<?> type) {
        try {
            Class<?> chainType = Class.forName(CHAIN, false, type.getClassLoader());
            for (String name : factory.getBeanDefinitionNames()) {
                BeanDefinition definition = factory.getBeanDefinition(name);
                if (!configName.equals(definition.getFactoryBeanName())) continue;
                Class<?> beanType = factory.getType(name, false);
                if (beanType != null && chainType.isAssignableFrom(beanType)) return true;
            }
        } catch (ClassNotFoundException ignored) {
            // Spring Security is optional.
        }
        return false;
    }

    record Capture(Object proxy, Map<String, Object> chains) { }

    /**
     * 在普通 Bean 刷新（可能连带销毁重建 springSecurityFilterChain）之前，记录当前生效的
     * FilterChainProxy 与各链单例，供后续原地替换使用。
     */
    static Capture capture(ConfigurableListableBeanFactory factory, String configName, Class<?> configClass) {
        Map<String, Object> chains = new HashMap<>();
        Object proxy = null;
        try {
            proxy = SpringSecurityFilterState.proxyForFactory(factory);
            if (proxy == null && factory.containsSingleton("springSecurityFilterChain")) {
                try {
                    proxy = unwrap(factory.getBean("springSecurityFilterChain"));
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            Class<?> chainType = Class.forName(CHAIN, false, configClass.getClassLoader());
            for (String name : factory.getBeanDefinitionNames()) {
                try {
                    BeanDefinition definition = factory.getBeanDefinition(name);
                    if (!configName.equals(definition.getFactoryBeanName())) continue;
                    Class<?> beanType = factory.getType(name, false);
                    if (beanType == null || !chainType.isAssignableFrom(beanType)) continue;
                    if (factory.containsSingleton(name)) chains.put(name, factory.getBean(name));
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        } catch (Throwable ignored) {
            // Spring Security is optional.
        }
        return new Capture(proxy, chains);
    }

    /**
     * 全量重建所有 SecurityFilterChain Bean（按新类字节码重新调用工厂方法），按容器相同的排序规则
     * 排序后整表替换 FilterChainProxy 的链列表。
     */
    static boolean reload(ConfigurableApplicationContext context, String configName, Class<?> configClass,
                          Capture capture) {
        try {
            ConfigurableListableBeanFactory factory = context.getBeanFactory();
            ClassLoader loader = configClass.getClassLoader();
            Class<?> chainType = Class.forName(CHAIN, false, loader);

            // 先把变更配置类上新增/删除的 SecurityFilterChain @Bean 定义同步到 BeanFactory
            if (SpringBeanDefinitionSyncer.isConfigurationClass(configClass)
                    && !SpringBeanRefresher.hasInheritedBeanMethods(configClass)) {
                syncChainDefinitions(context, configName, configClass, chainType);
            }

            List<String> beanNames = new ArrayList<>();
            for (String name : factory.getBeanNamesForType(chainType, true, false)) {
                if (factory.isSingleton(name)) beanNames.add(name);
            }
            if (beanNames.isEmpty()) return false;

            // 先解析全部链工厂方法与参数，任何一条失败都不动当前生效链
            List<ChainPlan> plans = new ArrayList<>();
            for (String beanName : beanNames) {
                if (!factory.containsBeanDefinition(beanName)) {
                    // registerSingleton 手动注册的链：没有工厂方法，保留原实例参与排序
                    plans.add(new ChainPlan(beanName, null, null, null, false));
                    continue;
                }
                BeanDefinition definition = factory.getBeanDefinition(beanName);
                String factoryBeanName = definition.getFactoryBeanName();
                String factoryMethodName = definition.getFactoryMethodName();
                if (factoryMethodName == null) {
                    HotReloadLog.warn("[spring] unsupported security chain definition '" + beanName + "'; restart required");
                    return false;
                }
                Object configBean = null;
                Class<?> configUserClass = configClass;
                boolean proxied = false;
                if (factoryBeanName != null) {
                    configBean = factory.getBean(factoryBeanName);
                    if (configBean == null) return false;
                    configUserClass = ClassUtils.getUserClass(configBean.getClass());
                    proxied = configBean.getClass() != configUserClass
                            && Enhancer.isEnhanced(configBean.getClass());
                }
                Method method = findMethod(configUserClass, factoryMethodName);
                if (method == null && factoryBeanName == null) {
                    // 静态 @Bean：BeanDefinition 可能不带 factoryBeanName，回退查找声明该静态方法的配置类
                    method = findStaticChainMethod(factory, configClass, factoryMethodName, chainType);
                }
                if (method == null || !chainType.isAssignableFrom(method.getReturnType())) {
                    HotReloadLog.warn("[spring] unsupported security chain factory '" + beanName + "'; restart required");
                    return false;
                }
                Object[] args = resolveArguments(context, factory, factoryBeanName == null ? configName : factoryBeanName, method);
                if (args == null) return false;
                plans.add(new ChainPlan(beanName, configBean, method, args, proxied));
            }

            // 找到已观察（链列表被包装过）的 FilterChainProxy，才能原地整表替换
            Object proxy = SpringSecurityFilterState.proxyForFactory(factory);
            if (proxy == null && capture != null) proxy = capture.proxy();
            if (proxy == null && factory.containsSingleton("springSecurityFilterChain")) {
                try {
                    proxy = unwrap(factory.getBean("springSecurityFilterChain"));
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            if (proxy == null || !SpringSecurityFilterState.isObserved(proxy)) {
                HotReloadLog.warn("[spring] security filter chain is not observed yet; restart required");
                return false;
            }
            SpringSecurityFilterState.rememberProxy(factory, proxy);

            Map<Object, Object> oldToNew = new IdentityHashMap<>();
            Map<String, Object> newByName = new LinkedHashMap<>();
            List<ChainEntry> entries = new ArrayList<>();
            for (ChainPlan plan : plans) {
                String beanName = plan.beanName();
                Object old = SpringSecurityFilterState.currentChainFor(proxy, beanName);
                if (old == null && capture != null) old = capture.chains().get(beanName);
                if (old == null && factory.containsSingleton(beanName)) {
                    try {
                        old = factory.getBean(beanName);
                    } catch (Throwable ignored) {
                        // ignore
                    }
                }
                Object newChain;
                if (plan.method() == null) {
                    if (old == null) continue;
                    newChain = old;
                } else {
                    newChain = invokeFactoryMethod(plan.configBean(), plan.method(), plan.args(), plan.proxied());
                    if (!chainType.isInstance(newChain)) return false;
                }
                newByName.put(beanName, newChain);
                if (old != null && old != newChain) oldToNew.put(old, newChain);
                entries.add(new ChainEntry(beanName, newChain, resolveOrder(newChain, plan.method())));
            }
            if (newByName.isEmpty()) return false;

            sortChains(factory, entries);
            List<Object> ordered = new ArrayList<>(entries.size());
            for (ChainEntry entry : entries) ordered.add(entry.chain());
            if (!SpringSecurityFilterState.replaceAll(proxy, factory, ordered, oldToNew, newByName)) return false;
            refreshChainDependents(factory, beanNames);
            HotReloadLog.info("[spring] security filter chains rebuilt: " + ordered.size());
            return true;
        } catch (Exception | LinkageError e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null
                    ? e.getCause() : e;
            HotReloadLog.warn("[spring] security filter chain rebuild failed: " + cause);
            return false;
        }
    }

    private record ChainPlan(String beanName, Object configBean, Method method, Object[] args, boolean proxied) { }

    /**
     * 只同步变更配置类上的 SecurityFilterChain @Bean 定义：新增的链方法注册定义、删除的链方法注销定义，
     * 其它 @Bean 仍交给 {@link SpringBeanDefinitionSyncer}。
     */
    private static void syncChainDefinitions(ConfigurableApplicationContext context, String configName,
                                             Class<?> configClass, Class<?> chainType) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        if (!(factory instanceof BeanDefinitionRegistry registry)) return;
        Map<String, String> existing = new LinkedHashMap<>();
        Set<String> existingMethods = new HashSet<>();
        for (String name : factory.getBeanDefinitionNames()) {
            try {
                BeanDefinition definition = factory.getBeanDefinition(name);
                if (definition.getFactoryMethodName() == null) continue;
                boolean owned = configName.equals(definition.getFactoryBeanName());
                if (!owned && definition.getFactoryBeanName() == null) {
                    String beanClassName = definition.getBeanClassName();
                    if (configClass.getName().equals(beanClassName)) {
                        owned = true;
                    } else {
                        Method declared = findMethod(configClass, definition.getFactoryMethodName());
                        owned = declared != null && Modifier.isStatic(declared.getModifiers());
                    }
                }
                if (!owned) continue;
                Class<?> beanType = factory.getType(name, false);
                if (beanType != null && chainType.isAssignableFrom(beanType)) {
                    existing.put(name, definition.getFactoryMethodName());
                    existingMethods.add(definition.getFactoryMethodName());
                }
            } catch (Throwable ignored) {
                // ignore
            }
        }
        Map<String, Method> newMethods = new LinkedHashMap<>();
        for (Method method : configClass.getDeclaredMethods()) {
            if (SpringAnnotations.hasAnnotation(method.getAnnotations(), BEAN, 0)
                    && chainType.isAssignableFrom(method.getReturnType())) {
                newMethods.put(method.getName(), method);
            }
        }
        for (Map.Entry<String, String> entry : existing.entrySet()) {
            if (newMethods.containsKey(entry.getValue())) continue;
            try {
                if (factory instanceof DefaultSingletonBeanRegistry singletonRegistry
                        && singletonRegistry.containsSingleton(entry.getKey())) {
                    singletonRegistry.destroySingleton(entry.getKey());
                }
                registry.removeBeanDefinition(entry.getKey());
                HotReloadLog.info("[spring] removed security chain definition: " + entry.getKey());
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] cannot remove security chain definition " + entry.getKey() + ": " + t);
            }
        }
        for (Map.Entry<String, Method> entry : newMethods.entrySet()) {
            String methodName = entry.getKey();
            if (existingMethods.contains(methodName)) continue;
            String beanName = resolveBeanName(entry.getValue());
            if (registry.containsBeanDefinition(beanName)) continue;
            try {
                GenericBeanDefinition definition = new GenericBeanDefinition();
                definition.setFactoryBeanName(configName);
                definition.setFactoryMethodName(methodName);
                registry.registerBeanDefinition(beanName, definition);
                HotReloadLog.info("[spring] added security chain definition: " + beanName
                        + " (method " + methodName + ")");
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] cannot register security chain definition " + beanName + ": " + t);
            }
        }
    }

    private static String resolveBeanName(Method method) {
        try {
            for (java.lang.annotation.Annotation annotation : method.getAnnotations()) {
                if (!annotation.annotationType().getName().equals(BEAN)) continue;
                for (String attribute : new String[]{"name", "value"}) {
                    try {
                        Method attributeMethod = annotation.annotationType().getMethod(attribute);
                        Object value = attributeMethod.invoke(annotation);
                        if (value instanceof String[] names && names.length > 0 && !names[0].isBlank()) {
                            return names[0].trim();
                        }
                    } catch (NoSuchMethodException ignored) {
                        // try next attribute
                    }
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        return method.getName();
    }

    /**
     * 解析链工厂方法参数：支持 BeanFactory 标准依赖解析（HttpSecurity prototype / @Qualifier / 泛型），
     * 并补充 @Value（占位符与 SpEL）、Optional、缺失时非必需解析回退；失败或歧义仍告警并提示重启。
     */
    private static Object[] resolveArguments(ConfigurableApplicationContext context,
                                             ConfigurableListableBeanFactory factory, String configBeanName,
                                             Method method) {
        int count = method.getParameterCount();
        Object[] args = new Object[count];
        for (int i = 0; i < count; i++) {
            MethodParameter parameter = new MethodParameter(method, i);
            try {
                Object value = resolveParameter(context, factory, configBeanName, parameter);
                if (value == null) {
                    HotReloadLog.warn("[spring] cannot resolve parameter #" + i + " ("
                            + method.getParameterTypes()[i].getName() + ") of security chain factory '"
                            + method.getName() + "'; restart required");
                    return null;
                }
                args[i] = value;
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] cannot resolve parameter #" + i + " ("
                        + method.getParameterTypes()[i].getName() + ") of security chain factory '"
                        + method.getName() + "': " + t + "; restart required");
                return null;
            }
        }
        return args;
    }

    private static Object resolveParameter(ConfigurableApplicationContext context,
                                           ConfigurableListableBeanFactory factory,
                                           String configBeanName, MethodParameter parameter) {
        Class<?> type = parameter.getParameterType();
        try {
            Object value = factory.resolveDependency(new DependencyDescriptor(parameter, true), configBeanName);
            if (value != null) {
                return value;
            }
        } catch (Throwable ignored) {
            // fall through to wrappers / @Value
        }
        try {
            Object value = factory.resolveDependency(new DependencyDescriptor(parameter, false), configBeanName);
            if (value != null) {
                return value;
            }
        } catch (Throwable ignored) {
            // fall through to Optional / @Value
        }
        if (Optional.class.isAssignableFrom(type)) {
            try {
                Object nested = factory.resolveDependency(
                        new DependencyDescriptor(parameter.nestedIfOptional(), false), configBeanName);
                return Optional.ofNullable(nested);
            } catch (Throwable ignored) {
                return Optional.empty();
            }
        }
        Value valueAnnotation = parameter.getParameterAnnotation(Value.class);
        if (valueAnnotation != null) {
            String raw = valueAnnotation.value();
            if (raw != null) {
                Object candidate = context.getEnvironment().resolvePlaceholders(raw);
                BeanExpressionResolver resolver = factory.getBeanExpressionResolver();
                if (resolver != null && candidate instanceof String text && text.contains("#{")) {
                    candidate = resolver.evaluate(text, new BeanExpressionContext(factory, null));
                }
                return factory.getTypeConverter().convertIfNecessary(candidate, type);
            }
        }
        return null;
    }

    private static Object invokeFactoryMethod(Object config, Method method, Object[] args, boolean proxied)
            throws Exception {
        if (Modifier.isStatic(method.getModifiers())) {
            method.setAccessible(true);
            return method.invoke(null, args);
        }
        if (!proxied) {
            method.setAccessible(true);
            return method.invoke(config, args);
        }
        try {
            // Invoke the original method body; the CGLIB override would return the old singleton Bean.
            return MethodHandles.privateLookupIn(method.getDeclaringClass(), MethodHandles.lookup())
                    .unreflectSpecial(method, method.getDeclaringClass()).bindTo(config)
                    .invokeWithArguments(args);
        } catch (Exception e) {
            throw e;
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    private record ChainEntry(String beanName, Object chain, int order) { }

    private static int resolveOrder(Object chain, Method method) {
        try {
            if (chain instanceof Ordered ordered) return ordered.getOrder();
            Integer classOrder = OrderUtils.getOrder(chain.getClass());
            if (classOrder != null) return classOrder;
            if (method != null) {
                MergedAnnotations annotations = MergedAnnotations.from(
                        method, MergedAnnotations.SearchStrategy.TYPE_HIERARCHY);
                Integer order = annotations.get(Order.class).getValue("value", Integer.class).orElse(null);
                if (order != null) return order;
                Integer priority = annotations.get("jakarta.annotation.Priority")
                        .getValue("value", Integer.class).orElse(null);
                if (priority != null) return priority;
            }
        } catch (Throwable ignored) {
            // fall through to default order
        }
        return Ordered.LOWEST_PRECEDENCE;
    }

    private static void sortChains(ConfigurableListableBeanFactory factory, List<ChainEntry> entries) {
        Comparator<Object> custom = factory instanceof DefaultListableBeanFactory listable
                ? listable.getDependencyComparator() : null;
        if (custom != null && custom.getClass() != AnnotationAwareOrderComparator.class) {
            try {
                entries.sort((a, b) -> custom.compare(a.chain(), b.chain()));
                return;
            } catch (Throwable ignored) {
                // 自定义比较器失败时回退到注解顺序
            }
        }
        entries.sort(Comparator.comparingInt(ChainEntry::order));
    }

    /** 依赖旧链的应用 Bean 重建，使它们的引用拿到当前生效的链。 */
    private static void refreshChainDependents(ConfigurableListableBeanFactory factory, List<String> chainNames) {
        for (String chainName : chainNames) {
            for (String dependent : factory.getDependentBeans(chainName)) {
                try {
                    if (isInternalSecurityType(factory.getType(dependent, false))) continue;
                    if (factory instanceof DefaultSingletonBeanRegistry registry
                            && registry.containsSingleton(dependent)) {
                        registry.destroySingleton(dependent);
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        }
    }

    private static boolean isInternalSecurityType(Class<?> type) {
        while (type != null) {
            if (type.getName().equals(
                    "org.springframework.security.config.annotation.web.configuration.WebSecurityConfiguration")) {
                return true;
            }
            type = type.getSuperclass();
        }
        return false;
    }

    /**
     * 定位 static @Bean 形式的 SecurityFilterChain 工厂方法：优先当前变更配置类，
     * 再按 BeanDefinition / @Configuration Bean 反查其他配置类（兼容 Spring 将静态 @Bean 的
     * factoryBeanName 置空或指向不同配置类的场景）。
     */
    private static Method findStaticChainMethod(ConfigurableListableBeanFactory factory, Class<?> configClass,
                                                String methodName, Class<?> chainType) {
        Method direct = findMethod(configClass, methodName);
        if (isUsableStaticChainMethod(direct, chainType)) {
            return direct;
        }
        String beanClassName = null;
        try {
            for (String name : factory.getBeanDefinitionNames()) {
                BeanDefinition definition = factory.getBeanDefinition(name);
                if (definition.getFactoryBeanName() == null && methodName.equals(definition.getFactoryMethodName())) {
                    String candidate = definition.getBeanClassName();
                    if (candidate != null && !candidate.isBlank()) {
                        beanClassName = candidate;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
            // fall through
        }
        if (beanClassName != null) {
            try {
                Class<?> candidate = Class.forName(beanClassName, false, configClass.getClassLoader());
                Method method = findMethod(candidate, methodName);
                if (isUsableStaticChainMethod(method, chainType)) {
                    return method;
                }
            } catch (Throwable ignored) {
                // fall through
            }
        }
        try {
            for (String configBeanName : factory.getBeanNamesForAnnotation(Configuration.class)) {
                try {
                    Object bean = factory.getBean(configBeanName);
                    Class<?> userClass = ClassUtils.getUserClass(bean.getClass());
                    Method method = findMethod(userClass, methodName);
                    if (isUsableStaticChainMethod(method, chainType)) {
                        return method;
                    }
                } catch (Throwable ignored) {
                    // ignore one candidate
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    private static boolean isUsableStaticChainMethod(Method method, Class<?> chainType) {
        return method != null && Modifier.isStatic(method.getModifiers())
                && chainType.isAssignableFrom(method.getReturnType());
    }

    static Method findMethod(Class<?> type, String name) {
        if (name == null) return null;
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            Method found = null;
            for (Method method : current.getDeclaredMethods()) {
                if (!method.getName().equals(name) || method.isBridge() || method.isSynthetic()) continue;
                if (found != null) return null; // 同一类内重载无法确定
                found = method;
            }
            if (found != null) return found; // 子类覆盖优先，不再被父类同名方法判为歧义
        }
        return null;
    }

    static Object unwrap(Object filter) throws ReflectiveOperationException {
        Class<?> type = filter.getClass();
        while (type != null && !type.getName().equals("org.springframework.security.web.FilterChainProxy")) {
            try {
                Field nested = type.getDeclaredField("springSecurityFilterChain");
                nested.setAccessible(true);
                Object inner = nested.get(filter);
                return inner == filter ? null : unwrap(inner);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        return type == null ? null : filter;
    }
}
