package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.MergedAnnotations;
import org.springframework.core.annotation.MergedAnnotations.SearchStrategy;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Dubbo 服务 / 引用热刷新（包内私有）。
 *
 * <p>Dubbo 的 {@code @DubboService} 会被启动期扫描成 {@code ServiceBean}（导出/注册由
 * {@code ServiceBean} / {@code DubboBootstrap} 完成），{@code @DubboReference} 由
 * {@code ReferenceAnnotationBeanPostProcessor} 注册成 {@code ReferenceBean}（生成消费端代理）。
 * 注解属性（version / timeout / 参数等）变化不会触发重新导出或重新 refer。</p>
 *
 * <p>类重定义后这里遍历活跃 Spring 上下文：</p>
 * <ul>
 *     <li>带 {@code @DubboService} 的重定义类 → 找到归属它的 {@code ServiceBean}（按 ref / id / interface
 *         或 Bean 名归属），先尝试调用 {@code unexport()}，再 {@code destroySingleton} + {@code getBean}
 *         触发重新导出与配置读取；</li>
 *     <li>带 {@code @DubboReference}（类级或字段级）的重定义类 → 找到对应接口的 {@code ReferenceBean}，
 *         {@code destroySingleton} + {@code getBean} 触发重新 refer；</li>
 *     <li>只匹配当前重定义类关联的 Bean；非注解类 no-op；逐类、逐 Bean 隔离异常。</li>
 * </ul>
 *
 * <p>Dubbo 类型在编译期不存在，全部通过类名 + 反射访问，注解类缺失时安全跳过。</p>
 */
final class SpringDubboRefresher {

    private static final String DUBBO_SERVICE_ANNOTATION =
            "org.apache.dubbo.config.annotation.DubboService";
    private static final String DUBBO_REFERENCE_ANNOTATION =
            "org.apache.dubbo.config.annotation.DubboReference";
    private static final String SERVICE_BEAN_CLASS = "org.apache.dubbo.config.spring.ServiceBean";
    private static final String REFERENCE_BEAN_CLASS = "org.apache.dubbo.config.spring.ReferenceBean";

    private SpringDubboRefresher() {
    }

    /**
     * 对被重定义的类，刷新其关联的 Dubbo ServiceBean / ReferenceBean。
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
        for (ConfigurableApplicationContext context : SpringContextRegistry.getActiveContexts()) {
            if (context == null) {
                continue;
            }
            try {
                refreshContext(context, targets);
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] dubbo refresh failed for context '"
                        + SpringFieldSupport.safeName(context) + "': " + t, t);
            }
        }
    }

    private static void refreshContext(ConfigurableApplicationContext context, List<Class<?>> targets) {
        ConfigurableListableBeanFactory factory = context.getBeanFactory();
        ClassLoader loader = classLoader(factory);
        Class<? extends Annotation> serviceAnnotation = asAnnotationType(loadClass(DUBBO_SERVICE_ANNOTATION, loader));
        Class<? extends Annotation> referenceAnnotation =
                asAnnotationType(loadClass(DUBBO_REFERENCE_ANNOTATION, loader));
        if (serviceAnnotation == null && referenceAnnotation == null) {
            HotReloadLog.debug("[spring] Dubbo annotations not present; skip dubbo refresh");
            return;
        }
        for (Class<?> cls : targets) {
            try {
                boolean serviceAnnotated = hasAnnotation(cls, serviceAnnotation);
                Set<Class<?>> referenceTypes = collectReferenceTargets(cls, referenceAnnotation);
                if (!serviceAnnotated && referenceTypes.isEmpty()) {
                    continue;
                }
                if (serviceAnnotated) {
                    refreshServiceBeans(factory, loader, cls);
                }
                if (!referenceTypes.isEmpty()) {
                    refreshReferenceBeans(factory, loader, cls, referenceTypes);
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] dubbo refresh failed for class " + cls.getName()
                        + " in context " + SpringFieldSupport.safeName(context) + ": " + t, t);
            }
        }
    }

    // ------------------------------------------------------------------
    // ServiceBean：unexport + 销毁单例重建
    // ------------------------------------------------------------------

    private static void refreshServiceBeans(ConfigurableListableBeanFactory factory,
                                            ClassLoader loader,
                                            Class<?> implClass) {
        Class<?> serviceBeanType = loadClass(SERVICE_BEAN_CLASS, loader);
        if (serviceBeanType == null) {
            HotReloadLog.debug("[spring] Dubbo ServiceBean class not present; skip service refresh for "
                    + implClass.getName());
            return;
        }
        Set<String> targetBeanNames = SpringFieldSupport.matchBeanNames(factory, List.of(implClass));
        Set<Object> targetBeans = Collections.newSetFromMap(new IdentityHashMap<>());
        for (String beanName : targetBeanNames) {
            Object bean = beanOrNull(factory, beanName);
            if (bean != null) {
                targetBeans.add(bean);
            }
        }
        List<String> candidateNames = findDubboBeanNames(factory, SERVICE_BEAN_CLASS, serviceBeanType);
        int refreshed = 0;
        for (String beanName : candidateNames) {
            try {
                Object serviceBean = resolveBeanInstance(factory, beanName, serviceBeanType);
                if (serviceBean == null) {
                    continue;
                }
                if (!belongsToServiceClass(serviceBean, implClass, targetBeanNames, targetBeans)) {
                    continue;
                }
                if (refreshServiceBean(factory, serviceBean, beanName, implClass)) {
                    refreshed++;
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] dubbo ServiceBean refresh failed for bean '" + beanName
                        + "' (" + implClass.getName() + "): " + t, t);
            }
        }
        if (refreshed == 0) {
            HotReloadLog.debug("[spring] no Dubbo ServiceBean matched for " + implClass.getName());
        } else {
            HotReloadLog.info("[spring] refreshed " + refreshed + " Dubbo ServiceBean(s) for "
                    + implClass.getName());
        }
    }

    private static boolean refreshServiceBean(ConfigurableListableBeanFactory factory,
                                              Object serviceBean,
                                              String beanName,
                                              Class<?> implClass) {
        Method unexport = SpringFieldSupport.findMethod(serviceBean.getClass(), "unexport");
        if (unexport != null) {
            try {
                unexport.invoke(serviceBean);
                HotReloadLog.debug("[spring] dubbo ServiceBean unexported for bean '" + beanName + "'");
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] dubbo ServiceBean unexport failed for bean '" + beanName
                        + "' (" + implClass.getName() + "), skip rebuild: " + rootCause(t), t);
                return false;
            }
        } else {
            HotReloadLog.debug("[spring] dubbo ServiceBean has no unexport(); rebuild directly for bean '"
                    + beanName + "'");
        }
        return rebuildBean(factory, beanName, serviceBean, "ServiceBean");
    }

    private static boolean belongsToServiceClass(Object serviceBean,
                                                 Class<?> implClass,
                                                 Set<String> targetBeanNames,
                                                 Set<Object> targetBeans) {
        Object id = readIdentifier(serviceBean);
        if (id instanceof String idValue
                && (targetBeanNames.contains(idValue) || implClass.getName().equals(idValue))) {
            return true;
        }
        Object ref = readRef(serviceBean);
        if (ref instanceof String refName) {
            if (targetBeanNames.contains(refName) || implClass.getName().equals(refName)) {
                return true;
            }
            // ref 明确指向另一个 Bean：不再按接口兜底，避免误伤同接口的其它 ServiceBean
            if (!targetBeanNames.isEmpty() && !targetBeans.isEmpty()) {
                return false;
            }
        } else if (ref != null) {
            if (targetBeans.contains(ref)) {
                return true;
            }
            if (SpringFieldSupport.targetClass(ref) == implClass) {
                return true;
            }
            if (!targetBeans.isEmpty()) {
                return false;
            }
        }
        return interfaceMatches(readInterface(serviceBean), implClass);
    }

    // ------------------------------------------------------------------
    // ReferenceBean：销毁单例重建
    // ------------------------------------------------------------------

    private static void refreshReferenceBeans(ConfigurableListableBeanFactory factory,
                                              ClassLoader loader,
                                              Class<?> ownerClass,
                                              Set<Class<?>> referenceTypes) {
        Class<?> referenceBeanType = loadClass(REFERENCE_BEAN_CLASS, loader);
        if (referenceBeanType == null) {
            HotReloadLog.debug("[spring] Dubbo ReferenceBean class not present; skip reference refresh for "
                    + ownerClass.getName());
            return;
        }
        List<String> candidateNames = findDubboBeanNames(factory, REFERENCE_BEAN_CLASS, referenceBeanType);
        int refreshed = 0;
        for (String beanName : candidateNames) {
            try {
                Object referenceBean = resolveBeanInstance(factory, beanName, referenceBeanType);
                if (referenceBean == null) {
                    continue;
                }
                if (!matchesReferenceInterface(referenceBean, referenceTypes)) {
                    continue;
                }
                if (rebuildBean(factory, beanName, referenceBean, "ReferenceBean")) {
                    refreshed++;
                }
            } catch (Throwable t) {
                HotReloadLog.warn("[spring] dubbo ReferenceBean refresh failed for bean '" + beanName
                        + "' (" + ownerClass.getName() + "): " + t, t);
            }
        }
        if (refreshed == 0) {
            HotReloadLog.debug("[spring] no Dubbo ReferenceBean matched for " + ownerClass.getName());
        } else {
            HotReloadLog.info("[spring] refreshed " + refreshed + " Dubbo ReferenceBean(s) for "
                    + ownerClass.getName());
        }
    }

    private static boolean matchesReferenceInterface(Object referenceBean, Set<Class<?>> referenceTypes) {
        Object iface = readInterface(referenceBean);
        if (iface == null) {
            return false;
        }
        for (Class<?> target : referenceTypes) {
            if (interfaceMatches(iface, target)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Bean 销毁重建 / 定位
    // ------------------------------------------------------------------

    private static boolean rebuildBean(ConfigurableListableBeanFactory factory,
                                       String beanName,
                                       Object oldInstance,
                                       String kind) {
        boolean exists;
        String factoryBeanName = BeanFactory.FACTORY_BEAN_PREFIX + beanName;
        try {
            exists = factory.containsBean(beanName) || factory.containsSingleton(beanName)
                    || factory.containsSingleton(factoryBeanName);
        } catch (Throwable t) {
            exists = false;
        }
        if (!exists) {
            HotReloadLog.debug("[spring] dubbo " + kind + " bean '" + beanName
                    + "' is not registered; skip rebuild");
            return false;
        }
        boolean destroyed = destroySingleton(factory, beanName);
        try {
            if (factory.containsBean(factoryBeanName) || factory.containsSingleton(factoryBeanName)) {
                destroyed |= destroySingleton(factory, factoryBeanName);
            }
        } catch (Throwable ignored) {
            // ignore: FactoryBean 名称检查失败不影响主流程
        }
        if (!destroyed) {
            HotReloadLog.warn("[spring] dubbo " + kind + " bean '" + beanName
                    + "' could not be destroyed; skip rebuild");
            return false;
        }
        try {
            Object rebuilt = factory.getBean(beanName);
            if (rebuilt == null) {
                HotReloadLog.warn("[spring] dubbo " + kind + " rebuild returned null for bean '"
                        + beanName + "'");
                return false;
            }
            HotReloadLog.info("[spring] dubbo " + kind + " rebuilt for bean '" + beanName + "'"
                    + (rebuilt == oldInstance ? " (instance reused)" : ""));
            return true;
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] dubbo " + kind + " rebuild failed for bean '" + beanName
                    + "': " + t, t);
            return false;
        }
    }

    /**
     * Spring 7 把 destroySingleton 从接口移到了 DefaultSingletonBeanRegistry 实现上，这里做兼容调用。
     */
    private static boolean destroySingleton(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            if (factory instanceof DefaultSingletonBeanRegistry registry) {
                registry.destroySingleton(beanName);
                return true;
            }
            Method method = factory.getClass().getMethod("destroySingleton", String.class);
            method.setAccessible(true);
            method.invoke(factory, beanName);
            return true;
        } catch (Throwable t) {
            HotReloadLog.warn("[spring] dubbo destroySingleton failed for bean '" + beanName
                    + "': " + t);
            return false;
        }
    }

    private static List<String> findDubboBeanNames(ConfigurableListableBeanFactory factory,
                                                   String className,
                                                   Class<?> targetType) {
        Set<String> names = new LinkedHashSet<>();
        if (targetType != null) {
            try {
                for (String name : factory.getBeanNamesForType(targetType, true, false)) {
                    addNormalizedName(names, name);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot list beans of type " + targetType.getName() + ": " + t);
            }
        }
        try {
            for (String name : SpringFieldSupport.findBeansOfType(factory, className)) {
                addNormalizedName(names, name);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot list beans of type " + className + ": " + t);
        }
        try {
            for (String name : factory.getBeanDefinitionNames()) {
                if (name == null || name.isBlank() || name.startsWith(BeanFactory.FACTORY_BEAN_PREFIX)) {
                    continue;
                }
                try {
                    Class<?> factoryType = factory.getType(BeanFactory.FACTORY_BEAN_PREFIX + name, false);
                    if (factoryType != null && targetType != null && targetType.isAssignableFrom(factoryType)) {
                        names.add(name);
                        continue;
                    }
                } catch (Throwable ignored) {
                    // try singleton checks below
                }
                try {
                    if (factory.containsSingleton(name)
                            && targetType != null && targetType.isInstance(factory.getSingleton(name))) {
                        names.add(name);
                        continue;
                    }
                    String factoryName = BeanFactory.FACTORY_BEAN_PREFIX + name;
                    if (factory.containsSingleton(factoryName)
                            && targetType != null && targetType.isInstance(factory.getSingleton(factoryName))) {
                        names.add(name);
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot scan bean definitions for " + className + ": " + t);
        }
        return new ArrayList<>(names);
    }

    private static void addNormalizedName(Set<String> names, String name) {
        if (name == null || name.isBlank()) {
            return;
        }
        names.add(name.startsWith(BeanFactory.FACTORY_BEAN_PREFIX)
                ? name.substring(BeanFactory.FACTORY_BEAN_PREFIX.length()) : name);
    }

    private static Object resolveBeanInstance(ConfigurableListableBeanFactory factory,
                                              String beanName,
                                              Class<?> targetType) {
        String factoryBeanName = BeanFactory.FACTORY_BEAN_PREFIX + beanName;
        try {
            if (factory.containsBean(factoryBeanName)) {
                Object factoryBean = factory.getBean(factoryBeanName);
                if (targetType.isInstance(factoryBean)) {
                    return factoryBean;
                }
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot resolve dubbo FactoryBean '&" + beanName + "': " + t);
        }
        try {
            Object bean = factory.getBean(beanName);
            if (targetType.isInstance(bean)) {
                return bean;
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot resolve dubbo bean '" + beanName + "': " + t);
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 注解 / 归属信息读取
    // ------------------------------------------------------------------

    private static boolean hasAnnotation(AnnotatedElement element, Class<? extends Annotation> annotationType) {
        if (element == null || annotationType == null) {
            return false;
        }
        try {
            if (AnnotatedElementUtils.hasAnnotation(element, annotationType)) {
                return true;
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read @" + annotationType.getSimpleName() + " on "
                    + element + ": " + t);
        }
        try {
            return MergedAnnotations.from(element, SearchStrategy.TYPE_HIERARCHY).stream()
                    .anyMatch(merged -> annotationType.getName().equals(merged.getType().getName()));
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 收集类上的 {@code @DubboReference} 关联的目标接口：类级注解取类本身，字段级注解取字段类型。
     */
    private static Set<Class<?>> collectReferenceTargets(Class<?> cls,
                                                         Class<? extends Annotation> referenceAnnotation) {
        Set<Class<?>> types = new LinkedHashSet<>();
        if (cls == null || referenceAnnotation == null) {
            return types;
        }
        try {
            if (hasAnnotation(cls, referenceAnnotation)) {
                types.add(cls);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read class-level @DubboReference on " + cls.getName()
                    + ": " + t);
        }
        for (Class<?> current = cls; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                try {
                    if (field.isSynthetic()) {
                        continue;
                    }
                    if (hasAnnotation(field, referenceAnnotation)) {
                        Class<?> fieldType = field.getType();
                        if (fieldType != null && fieldType != Object.class) {
                            types.add(fieldType);
                        }
                    }
                } catch (Throwable t) {
                    HotReloadLog.debug("[spring] cannot inspect field " + current.getName() + "."
                            + field.getName() + ": " + t);
                }
            }
        }
        return types;
    }

    private static Object readInterface(Object bean) {
        if (bean == null) {
            return null;
        }
        Object value = invokeNoArg(bean, "getInterface");
        if (isInterfaceValue(value)) {
            return value;
        }
        value = invokeNoArg(bean, "getInterfaceClass");
        if (isInterfaceValue(value)) {
            return value;
        }
        value = invokeNoArg(bean, "getInterfaceName");
        if (isInterfaceValue(value)) {
            return value;
        }
        for (String fieldName : new String[]{"interfaceClass", "interfaceName", "interface"}) {
            value = SpringFieldSupport.readField(bean, fieldName);
            if (isInterfaceValue(value)) {
                return value;
            }
        }
        return null;
    }

    private static boolean isInterfaceValue(Object value) {
        if (value instanceof Class<?>) {
            return true;
        }
        return value instanceof String text && !text.isBlank();
    }

    private static Object readRef(Object bean) {
        Object value = invokeNoArg(bean, "getRef");
        if (value != null) {
            return value;
        }
        return SpringFieldSupport.readField(bean, "ref");
    }

    private static Object readIdentifier(Object bean) {
        Object value = invokeNoArg(bean, "getId");
        if (value != null) {
            return value;
        }
        return SpringFieldSupport.readField(bean, "id");
    }

    private static boolean interfaceMatches(Object iface, Class<?> targetClass) {
        if (iface == null || targetClass == null) {
            return false;
        }
        if (iface instanceof Class<?> ifaceClass) {
            if (ifaceClass == targetClass) {
                return true;
            }
            if (ifaceClass == Object.class) {
                return false;
            }
            return ifaceClass.isAssignableFrom(targetClass) || targetClass.isAssignableFrom(ifaceClass);
        }
        if (iface instanceof String ifaceName) {
            return typeMatchesName(targetClass, ifaceName);
        }
        return false;
    }

    private static boolean typeMatchesName(Class<?> type, String name) {
        if (type == null || name == null) {
            return false;
        }
        if (name.equals(type.getName())) {
            return true;
        }
        for (Class<?> itf : type.getInterfaces()) {
            if (typeMatchesName(itf, name)) {
                return true;
            }
        }
        Class<?> superClass = type.getSuperclass();
        return superClass != null && superClass != Object.class && typeMatchesName(superClass, name);
    }

    // ------------------------------------------------------------------
    // 通用辅助
    // ------------------------------------------------------------------

    private static Object beanOrNull(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            return factory.getBean(beanName);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot resolve bean " + beanName + ": " + t);
            return null;
        }
    }

    private static Object invokeNoArg(Object target, String name) {
        if (target == null || name == null) {
            return null;
        }
        try {
            Method method = target.getClass().getMethod(name);
            method.setAccessible(true);
            return method.invoke(target);
        } catch (NoSuchMethodException ignored) {
            Method method = SpringFieldSupport.findMethod(target.getClass(), name);
            return SpringFieldSupport.invokeForValue(target, method);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot invoke " + name + " on "
                    + target.getClass().getName() + ": " + t);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Class<? extends Annotation> asAnnotationType(Class<?> type) {
        if (type == null || !type.isAnnotation()) {
            return null;
        }
        return (Class<? extends Annotation>) type;
    }

    private static ClassLoader classLoader(ConfigurableListableBeanFactory factory) {
        try {
            ClassLoader loader = factory.getBeanClassLoader();
            if (loader != null) {
                return loader;
            }
        } catch (Throwable ignored) {
            // try next loader
        }
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        return contextLoader != null ? contextLoader : SpringDubboRefresher.class.getClassLoader();
    }

    private static Class<?> loadClass(String className, ClassLoader loader) {
        try {
            return Class.forName(className, false, loader);
        } catch (Throwable notPresent) {
            try {
                return Class.forName(className, false, SpringDubboRefresher.class.getClassLoader());
            } catch (Throwable alsoNotPresent) {
                return null;
            }
        }
    }

    private static Throwable rootCause(Throwable t) {
        Throwable current = t;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }
}
