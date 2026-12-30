package lab.watt.hotreload.plugin.spring;

import lab.watt.hotreload.core.HotReloadLog;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Spring 插件的反射辅助（包内私有）：
 * <ul>
 *     <li>沿继承链查找 declared field / declared method 并 {@code setAccessible(true)}</li>
 *     <li>隔离异常的字段读写与方法调用（失败记日志并返回失败标记）</li>
 *     <li>按重定义类匹配 Bean 名（含 CGLIB 代理前缀、JDK 代理的目标类）</li>
 *     <li>代理 Bean 的可调用方法解析</li>
 * </ul>
 */
final class SpringFieldSupport {

    private SpringFieldSupport() {
    }

    // ------------------------------------------------------------------
    // 字段访问
    // ------------------------------------------------------------------

    /**
     * 沿继承链查找 declared field 并打开访问权限；找不到或无法访问时返回 null。
     */
    static Field findField(Class<?> type, String name) {
        if (type == null || name == null) {
            return null;
        }
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                // 继续向父类查找
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot access field " + c.getName() + "." + name + ": " + t);
                return null;
            }
        }
        return null;
    }

    /**
     * 按字段名读取属性值；失败时记日志并返回 null。
     */
    static Object readField(Object target, String name) {
        if (target == null) {
            return null;
        }
        Field field = findField(target.getClass(), name);
        if (field == null) {
            return null;
        }
        try {
            return field.get(target);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot read field " + name + " from "
                    + target.getClass().getName() + ": " + t);
            return null;
        }
    }

    /**
     * 按字段名写入属性值；失败时记日志并返回 false。
     */
    static boolean writeField(Object target, String name, Object value) {
        if (target == null) {
            return false;
        }
        Field field = findField(target.getClass(), name);
        if (field == null) {
            return false;
        }
        try {
            field.set(target, value);
            return true;
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot write field " + name + " on "
                    + target.getClass().getName() + ": " + t);
            return false;
        }
    }

    /**
     * 清空目标对象的指定 Map 字段；字段不存在/不是 Map/访问失败时返回 false。
     */
    static boolean clearMapField(Object target, String name) {
        Object value = readField(target, name);
        if (value instanceof java.util.Map<?, ?> map) {
            try {
                map.clear();
                return true;
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot clear map field " + name + ": " + t);
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 方法访问
    // ------------------------------------------------------------------

    /**
     * 沿继承链查找 declared method（按精确参数类型）并打开访问权限。
     */
    static Method findMethod(Class<?> type, String name, Class<?>... paramTypes) {
        if (type == null || name == null) {
            return null;
        }
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method method = c.getDeclaredMethod(name, paramTypes);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // 继续向父类查找
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] cannot access method " + c.getName() + "." + name + ": " + t);
                return null;
            }
        }
        return null;
    }

    /**
     * 反射调用方法并隔离异常；调用失败时记日志并返回 false。
     */
    static boolean invokeQuietly(Object target, Method method, Object... args) {
        if (method == null) {
            return false;
        }
        try {
            method.invoke(target, args);
            return true;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            HotReloadLog.debug("[spring] method invocation failed: " + method + ": " + cause);
            return false;
        }
    }

    /**
     * 反射调用方法并返回结果；失败时记日志并返回 null。
     */
    static Object invokeForValue(Object target, Method method, Object... args) {
        if (method == null) {
            return null;
        }
        try {
            return method.invoke(target, args);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            HotReloadLog.debug("[spring] method invocation failed: " + method + ": " + cause);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Bean 匹配与代理方法
    // ------------------------------------------------------------------

    /**
     * 按类名查找 Bean 名（该类可能不在插件编译期 classpath 上，用反射判断）。
     */
    static String[] findBeansOfType(ConfigurableListableBeanFactory factory, String className) {
        Class<?> targetType;
        try {
            targetType = Class.forName(className, false, factory.getBeanClassLoader());
        } catch (Throwable notPresent) {
            // 类不在 classpath
            return new String[0];
        }
        if (targetType == null) {
            return new String[0];
        }
        try {
            return factory.getBeanNamesForType(targetType, true, false);
        } catch (Throwable t) {
            // 兜底：遍历所有 Bean 定义用 instanceof 判断
            List<String> result = new ArrayList<>();
            for (String name : factory.getBeanDefinitionNames()) {
                try {
                    Object bean = factory.getBean(name);
                    if (bean != null && targetType.isInstance(bean)) {
                        result.add(name);
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            return result.toArray(new String[0]);
        }
    }

    /**
     * 找出 Bean 定义对应被重定义类的所有 Bean 名（含 CGLIB 代理前缀与 JDK 代理的目标类）。
     */
    static Set<String> matchBeanNames(ConfigurableListableBeanFactory factory, Collection<Class<?>> changedClasses) {
        Set<String> result = new LinkedHashSet<>();
        Set<String> changedNames = changedClassNames(changedClasses);
        if (changedNames.isEmpty()) {
            return result;
        }
        for (String beanName : factory.getBeanDefinitionNames()) {
            try {
                if (matchesBean(factory, beanName, changedNames)) {
                    result.add(beanName);
                }
            } catch (Throwable t) {
                HotReloadLog.debug("[spring] bean match skipped for " + beanName + ": " + t);
            }
        }
        return result;
    }

    static Set<String> changedClassNames(Collection<Class<?>> changedClasses) {
        Set<String> names = new LinkedHashSet<>();
        if (changedClasses != null) {
            for (Class<?> cls : changedClasses) {
                if (cls != null) {
                    names.add(cls.getName());
                }
            }
        }
        return names;
    }

    private static boolean matchesBean(ConfigurableListableBeanFactory factory, String beanName, Set<String> changedNames) {
        String beanClassName = resolveBeanClassName(factory, beanName);
        if (matchesClassName(beanClassName, changedNames)) {
            return true;
        }
        try {
            Class<?> type = factory.getType(beanName, false);
            if (type != null && matchesClassName(type.getName(), changedNames)) {
                return true;
            }
        } catch (Throwable ignored) {
            // ignore
        }
        try {
            if (factory.containsSingleton(beanName)) {
                Object bean = factory.getSingleton(beanName);
                if (bean != null) {
                    Class<?> target = targetClass(bean);
                    if (target != null && matchesClassName(target.getName(), changedNames)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return false;
    }

    /**
     * 类名匹配：精确匹配，或 CGLIB 代理类名（{@code Foo$$SpringCGLIB$$0}）、匿名/内部子类前缀匹配。
     */
    static boolean matchesClassName(String beanClassName, Set<String> changedNames) {
        if (beanClassName == null || changedNames.isEmpty()) {
            return false;
        }
        if (changedNames.contains(beanClassName)) {
            return true;
        }
        for (String changed : changedNames) {
            if (beanClassName.startsWith(changed + "$$") || beanClassName.startsWith(changed + "$")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 取 Bean 的真实用户类（兼容 CGLIB / JDK 代理）；失败返回 null。
     */
    static Class<?> targetClass(Object bean) {
        if (bean == null) {
            return null;
        }
        try {
            return AopProxyUtils.ultimateTargetClass(bean);
        } catch (Throwable t) {
            try {
                return AopUtils.getTargetClass(bean);
            } catch (Throwable ignored) {
                return bean.getClass();
            }
        }
    }

    /**
     * 把用户类上的方法映射为代理对象上可调用的方法。
     */
    static Method selectInvocableMethod(Method method, Class<?> targetClass) {
        if (method == null) {
            return null;
        }
        try {
            return AopUtils.selectInvocableMethod(method, targetClass);
        } catch (Throwable t) {
            HotReloadLog.debug("[spring] cannot select invocable method for " + method + ": " + t);
            return method;
        }
    }

    static String resolveBeanClassName(ConfigurableListableBeanFactory factory, String beanName) {
        try {
            BeanDefinition definition = factory.getBeanDefinition(beanName);
            String className = definition.getBeanClassName();
            if (className != null) {
                return className;
            }
            if (definition.getFactoryBeanName() != null) {
                Class<?> type = factory.getType(beanName, false);
                return type == null ? null : type.getName();
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return null;
    }

    static String safeName(org.springframework.context.ConfigurableApplicationContext context) {
        try {
            return context.getDisplayName();
        } catch (Throwable t) {
            return "?";
        }
    }
}
