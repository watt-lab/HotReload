package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;

import java.lang.instrument.Instrumentation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 重定义后重绑生成类静态字段里缓存的陈旧反射 Member（Method/Constructor/Field）。
 *
 * <p>JBR 增强重定义（{@code -XX:+AllowEnhancedClassRedefinition}）直接用新类文件的常量池，
 * 不保留旧常量池下标（标准 HotSpot 重定义会合并常量池）。重定义前创建的反射 Member 对象在
 * 创建时缓存了带旧常量池下标的原始注解字节，解析时却读取声明类当前（重定义后）的常量池，
 * 于是抛 {@code AnnotationFormatError: Wrong type at constant pool index} 或
 * {@code GenericSignatureFormatError}。</p>
 *
 * <p>Spring CGLIB 代理类在静态字段 {@code CGLIB$<method>$<n>$Method} 里缓存目标类方法，
 * JDK 动态代理类在静态字段 {@code m0..mN} 里缓存接口方法，这些缓存都不会随类重定义刷新，
 * 导致重定义后的 Controller/Service 所有反射注解解析失败直到重启。本类扫描已加载的生成类
 * （被重定义类的子类/接口实现类，或 {@code $$SpringCGLIB$$}、{@code $ByteBuddy$}、
 * {@code $Proxy} 等生成类）的静态 Member 字段：若其声明类是本次重定义类，则用重定义类上
 * 重新取得的等价 Member 通过 Unsafe 覆盖（可写 static final）。</p>
 *
 * <p>所有异常按类/字段隔离，只记日志，不影响重定义主流程；重复调用幂等。</p>
 */
public final class StaleReflectionRefresher {

    private static final String LOG_PREFIX = "[reflect-refresh] ";

    private StaleReflectionRefresher() {
    }

    /**
     * 测试钩子：为陈旧 Member 提供替换对象；生产实现见 {@link FreshResolver}。
     */
    interface MemberResolver {
        Member resolve(Class<?> redefinedClass, Member stale);
    }

    /**
     * 对已成功重定义的类重绑已加载生成类里缓存的陈旧反射 Member。
     */
    public static void refresh(Instrumentation instrumentation, Collection<Class<?>> redefinedClasses) {
        if (instrumentation == null || redefinedClasses == null || redefinedClasses.isEmpty()) {
            return;
        }
        try {
            Class<?>[] loaded = instrumentation.getAllLoadedClasses();
            refresh(loaded, redefinedClasses, new FreshResolver());
        } catch (Throwable t) {
            HotReloadLog.warn(LOG_PREFIX + "refresh failed: " + t, t);
        }
    }

    static int refresh(Class<?>[] loadedClasses, Collection<Class<?>> redefinedClasses,
                       MemberResolver resolver) {
        if (loadedClasses == null || loadedClasses.length == 0
                || redefinedClasses == null || redefinedClasses.isEmpty() || resolver == null) {
            return 0;
        }
        Set<Class<?>> redefinedSet = new LinkedHashSet<>();
        for (Class<?> cls : redefinedClasses) {
            if (cls != null) {
                redefinedSet.add(cls);
            }
        }
        if (redefinedSet.isEmpty()) {
            return 0;
        }
        int rebound = 0;
        int touchedClasses = 0;
        Set<Class<?>> seen = new HashSet<>();
        for (Class<?> candidate : loadedClasses) {
            if (candidate == null || candidate.isArray() || candidate.isPrimitive()
                    || redefinedSet.contains(candidate) || !seen.add(candidate)) {
                continue;
            }
            if (!isCandidate(candidate, redefinedSet)) {
                continue;
            }
            int classRebound = 0;
            Field[] fields;
            try {
                fields = candidate.getDeclaredFields();
            } catch (Throwable t) {
                HotReloadLog.debug(LOG_PREFIX + "cannot read fields of " + candidate.getName() + ": " + t);
                continue;
            }
            for (Field field : fields) {
                try {
                    if (!Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    Class<?> type = field.getType();
                    if (type != Method.class && type != Constructor.class && type != Field.class) {
                        continue;
                    }
                    field.setAccessible(true);
                    Object value = field.get(null);
                    if (!(value instanceof Member stale)) {
                        continue;
                    }
                    Class<?> declaring = stale.getDeclaringClass();
                    if (declaring == null || !redefinedSet.contains(declaring)) {
                        continue;
                    }
                    Member fresh = resolver.resolve(declaring, stale);
                    if (fresh == null || fresh == stale) {
                        continue;
                    }
                    if (UnsafeAccess.putStatic(field, fresh)) {
                        classRebound++;
                    } else {
                        try {
                            field.set(null, fresh);
                            classRebound++;
                        } catch (Throwable t) {
                            HotReloadLog.debug(LOG_PREFIX + "cannot rebind " + candidate.getName() + "."
                                    + field.getName() + ": " + t);
                        }
                    }
                } catch (Throwable t) {
                    HotReloadLog.debug(LOG_PREFIX + "skip field " + candidate.getName() + "."
                            + field.getName() + ": " + t);
                }
            }
            if (classRebound > 0) {
                touchedClasses++;
                rebound += classRebound;
            }
        }
        if (rebound > 0) {
            HotReloadLog.info(LOG_PREFIX + "rebound " + rebound + " stale reflection member(s) in "
                    + touchedClasses + " generated class(es)");
        }
        return rebound;
    }

    /**
     * 候选生成类：被重定义类的子类/实现类（CGLIB 子类、JDK 代理、ByteBuddy 子类等），
     * 或名字含已知代理/生成标记的类。
     */
    private static boolean isCandidate(Class<?> candidate, Set<Class<?>> redefined) {
        try {
            if (Proxy.isProxyClass(candidate)) {
                return true;
            }
        } catch (Throwable ignored) {
            // ignore
        }
        String name = candidate.getName();
        if (name.contains("$$SpringCGLIB$$") || name.contains("$$EnhancerByCGLIB$$")
                || name.contains("$ByteBuddy$") || name.contains("$HibernateProxy$")
                || name.contains("$MockitoMock$")) {
            return true;
        }
        for (Class<?> redefinedClass : redefined) {
            try {
                if (redefinedClass.isAssignableFrom(candidate)) {
                    return true;
                }
            } catch (Throwable ignored) {
                // ignore
            }
        }
        return false;
    }

    /**
     * 生产实现：从重定义类当前反射结果中查找与陈旧 Member 等价的成员（按名字 + 参数类型 +
     * 返回类型 / 修饰标志匹配，避免把同签名的 bridge 方法与真实方法混淆）。
     */
    static final class FreshResolver implements MemberResolver {

        private final Map<Class<?>, Map<String, Method>> methods = new HashMap<>();
        private final Map<Class<?>, Map<String, Constructor<?>>> constructors = new HashMap<>();
        private final Map<Class<?>, Map<String, Field>> fields = new HashMap<>();

        @Override
        public Member resolve(Class<?> redefinedClass, Member stale) {
            if (redefinedClass == null || stale == null) {
                return null;
            }
            try {
                if (stale instanceof Method method) {
                    return methods.computeIfAbsent(redefinedClass, FreshResolver::indexMethods)
                            .get(methodKey(method.getName(), method.getParameterTypes(),
                                    method.getReturnType(), method.isBridge(), method.isSynthetic()));
                }
                if (stale instanceof Constructor<?> constructor) {
                    return constructors.computeIfAbsent(redefinedClass, FreshResolver::indexConstructors)
                            .get(paramsKey(constructor.getParameterTypes()));
                }
                if (stale instanceof Field field) {
                    Field fresh = fields.computeIfAbsent(redefinedClass, FreshResolver::indexFields)
                            .get(field.getName());
                    if (fresh != null && fresh.getType() == field.getType()) {
                        return fresh;
                    }
                }
            } catch (Throwable t) {
                HotReloadLog.debug(LOG_PREFIX + "cannot resolve fresh member for "
                        + redefinedClass.getName() + "." + stale.getName() + ": " + t);
            }
            return null;
        }

        private static Map<String, Method> indexMethods(Class<?> cls) {
            Map<String, Method> map = new HashMap<>();
            Set<String> ambiguous = new HashSet<>();
            for (Method method : cls.getDeclaredMethods()) {
                String key = methodKey(method.getName(), method.getParameterTypes(),
                        method.getReturnType(), method.isBridge(), method.isSynthetic());
                if (ambiguous.contains(key)) {
                    continue;
                }
                if (map.putIfAbsent(key, method) != null) {
                    map.remove(key);
                    ambiguous.add(key);
                }
            }
            return map;
        }

        private static Map<String, Constructor<?>> indexConstructors(Class<?> cls) {
            Map<String, Constructor<?>> map = new HashMap<>();
            for (Constructor<?> constructor : cls.getDeclaredConstructors()) {
                map.putIfAbsent(paramsKey(constructor.getParameterTypes()), constructor);
            }
            return map;
        }

        private static Map<String, Field> indexFields(Class<?> cls) {
            Map<String, Field> map = new HashMap<>();
            for (Field field : cls.getDeclaredFields()) {
                map.putIfAbsent(field.getName(), field);
            }
            return map;
        }

        private static String methodKey(String name, Class<?>[] parameterTypes, Class<?> returnType,
                                        boolean bridge, boolean synthetic) {
            return name + paramsKey(parameterTypes) + "->" + returnType.getName()
                    + (bridge ? "#bridge" : "") + (synthetic ? "#synthetic" : "");
        }

        private static String paramsKey(Class<?>[] parameterTypes) {
            StringBuilder out = new StringBuilder("(");
            if (parameterTypes != null) {
                for (int i = 0; i < parameterTypes.length; i++) {
                    if (i > 0) {
                        out.append(',');
                    }
                    out.append(parameterTypes[i] == null ? "?" : parameterTypes[i].getName());
                }
            }
            return out.append(')').toString();
        }
    }
}
