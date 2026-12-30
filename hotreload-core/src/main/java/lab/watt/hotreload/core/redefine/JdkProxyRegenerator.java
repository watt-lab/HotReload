package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;
import org.objectweb.asm.ClassReader;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * JDK 动态代理（{@code jdk.proxyN.$ProxyNN} / {@code com.sun.proxy.$ProxyNN}）重生成。
 *
 * <p>被代理接口成功重定义后（例如接口方法体被 JBR 结构重定义更新），旧代理类仍是按旧接口生成的字节码。
 * 这里找出「接口与本次重定义类有交集」的已加载 JDK 代理类，反射调用
 * {@code java.lang.reflect.ProxyGenerator#generateProxyClass} 重新生成同名的代理类字节，
 * 校验类名与接口集与原代理一致后，用 {@link Instrumentation#redefineClasses} 原地替换。</p>
 *
 * <p>约束与失败隔离：</p>
 * <ul>
 *   <li>接口集/接口层级发生变化的代理无法按旧结构 redefine，跳过并提示重启；</li>
 *   <li>JDK 17–25 内部 API 访问受限（{@code java.lang.reflect.ProxyGenerator} 为包内私有）、
 *       JDK 版本间签名变化、生成失败等，全部只 {@link HotReloadLog#warn} 并返回跳过结果，
 *       绝不抛出，不影响主重定义流程与已成功类的记录；</li>
 *   <li>纯逻辑（是否受影响、接口集比较、判定、生成字节校验）拆成静态方法便于单测。</li>
 * </ul>
 */
public final class JdkProxyRegenerator {

    private static final String PROXY_GENERATOR_CLASS = "java.lang.reflect.ProxyGenerator";
    private static final String INTERFACE_CHANGED_HINT =
            "被代理接口集合已变化，JDK 动态代理无法按旧结构重定义，需要重启应用";
    private static final String GENERATOR_UNAVAILABLE_HINT =
            "JDK ProxyGenerator 不可用或受访问限制（可加 --add-opens java.base/java.lang.reflect=ALL-UNNAMED），"
                    + "代理类未能重生成，需要重启应用";

    private final Instrumentation instrumentation;

    public JdkProxyRegenerator(Instrumentation instrumentation) {
        this.instrumentation = instrumentation;
    }

    // ------------------------------------------------------------------
    // 纯逻辑 helper
    // ------------------------------------------------------------------

    /**
     * 判断某个已加载类是否是 JDK 动态代理类（失败时返回 false）。
     */
    public static boolean isJdkProxyClass(Class<?> cls) {
        if (cls == null) {
            return false;
        }
        try {
            return Proxy.isProxyClass(cls);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 接口数组 → 排序后的接口名列表（顺序无关比较用）。
     */
    public static List<String> interfaceNames(Class<?>[] interfaces) {
        if (interfaces == null || interfaces.length == 0) {
            return List.of();
        }
        List<String> names = new ArrayList<>(interfaces.length);
        for (Class<?> itf : interfaces) {
            if (itf != null) {
                names.add(itf.getName());
            }
        }
        Collections.sort(names);
        return List.copyOf(names);
    }

    /**
     * 两个接口名集合是否相同（忽略顺序与重复）。
     */
    public static boolean interfaceSetsEqual(Collection<String> left, Collection<String> right) {
        Set<String> leftSet = left == null ? Set.of() : new TreeSet<>(left);
        Set<String> rightSet = right == null ? Set.of() : new TreeSet<>(right);
        return leftSet.equals(rightSet);
    }

    /**
     * 代理类是否受本次重定义影响：是 JDK 代理且其实现的接口与重定义接口名有交集。
     */
    public static boolean isAffectedProxy(Class<?> proxyClass, Set<String> redefinedInterfaceNames) {
        if (!isJdkProxyClass(proxyClass)
                || redefinedInterfaceNames == null
                || redefinedInterfaceNames.isEmpty()) {
            return false;
        }
        try {
            for (Class<?> itf : proxyClass.getInterfaces()) {
                if (redefinedInterfaceNames.contains(itf.getName())) {
                    return true;
                }
            }
        } catch (Throwable t) {
            return false;
        }
        return false;
    }

    /**
     * 代理重生成判定（纯函数）。
     *
     * @param proxyClass         是否是 JDK 动态代理类
     * @param affected           代理接口是否与本次重定义接口有交集
     * @param interfacesBefore   重定义前记录的代理接口集（名字集合）
     * @param interfacesAfter    当前代理接口集（名字集合）
     * @param generatorAvailable {@code java.lang.reflect.ProxyGenerator} 是否存在
     */
    public static Decision decide(boolean proxyClass, boolean affected, Collection<String> interfacesBefore,
                                  Collection<String> interfacesAfter, boolean generatorAvailable) {
        if (!proxyClass) {
            return Decision.SKIP_NOT_PROXY;
        }
        if (!affected) {
            return Decision.SKIP_NOT_AFFECTED;
        }
        if (!interfaceSetsEqual(interfacesBefore, interfacesAfter)) {
            return Decision.SKIP_INTERFACE_CHANGED;
        }
        if (!generatorAvailable) {
            return Decision.SKIP_GENERATOR_UNAVAILABLE;
        }
        return Decision.REGENERATE;
    }

    /**
     * {@code java.lang.reflect.ProxyGenerator} 是否存在（类存在守卫）。
     */
    public static boolean isProxyGeneratorAvailable() {
        try {
            Class.forName(PROXY_GENERATOR_CLASS, false, null);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 校验新生成的代理字节是否可安全替换旧代理：类名必须一致、接口集必须一致。
     */
    public static boolean isCompatibleGeneratedProxy(String expectedProxyName,
                                                     Collection<String> expectedInterfaces,
                                                     byte[] generatedBytes) {
        if (expectedProxyName == null || generatedBytes == null) {
            return false;
        }
        try {
            ClassReader reader = new ClassReader(generatedBytes);
            String generatedName = reader.getClassName().replace('/', '.');
            if (!generatedName.equals(expectedProxyName)) {
                return false;
            }
            List<String> generatedInterfaces = new ArrayList<>();
            for (String itf : reader.getInterfaces()) {
                generatedInterfaces.add(itf.replace('/', '.'));
            }
            return interfaceSetsEqual(expectedInterfaces, generatedInterfaces);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 生成代理类字节：通过反射调用 JDK 内部 {@code ProxyGenerator#generateProxyClass}；
     * 类不存在、访问受限、签名不匹配或调用失败时返回 null（由调用方告警跳过）。
     */
    public byte[] generateProxyBytes(Class<?> proxyClass) {
        if (proxyClass == null) {
            return null;
        }
        try {
            Class<?> generator = Class.forName(PROXY_GENERATOR_CLASS, false, null);
            byte[] bytes = tryGenerate(generator, proxyClass);
            if (bytes != null) {
                return bytes;
            }
            // JDK 17+ 模块封装：尝试经 Instrumentation.redefineModule 把 java.lang.reflect 包开放给当前模块
            if (openReflectPackage()) {
                return tryGenerate(generator, proxyClass);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("cannot generate proxy bytes for " + proxyClass.getName() + ": " + t);
        }
        return null;
    }

    private byte[] tryGenerate(Class<?> generator, Class<?> proxyClass) {
        ClassLoader loader = proxyClass.getClassLoader();
        Class<?>[] interfaces = proxyClass.getInterfaces();
        int accessFlags = proxyClass.getModifiers() & (Modifier.PUBLIC | Modifier.FINAL);
        for (Method method : generator.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())
                    || !"generateProxyClass".equals(method.getName())
                    || method.getReturnType() != byte[].class) {
                continue;
            }
            Object[] arguments = buildGeneratorArguments(method.getParameterTypes(), proxyClass, loader,
                    interfaces, accessFlags);
            if (arguments == null) {
                continue;
            }
            try {
                if (!method.trySetAccessible()) {
                    continue;
                }
                Object result = method.invoke(null, arguments);
                if (result instanceof byte[] bytes && bytes.length > 0) {
                    return bytes;
                }
            } catch (Throwable t) {
                HotReloadLog.debug("ProxyGenerator call failed via " + method + ": " + t);
            }
        }
        return null;
    }

    /**
     * 按 JDK 版本的实际参数类型组装 ProxyGenerator.generateProxyClass 实参；
     * 不认识的签名返回 null（跳过该候选方法）。
     */
    private static Object[] buildGeneratorArguments(Class<?>[] parameterTypes, Class<?> proxyClass,
                                                  ClassLoader loader, Class<?>[] interfaces, int accessFlags) {
        Object[] arguments = new Object[parameterTypes.length];
        boolean hasName = false;
        for (int i = 0; i < parameterTypes.length; i++) {
            Class<?> type = parameterTypes[i];
            if (type == ClassLoader.class) {
                arguments[i] = loader;
            } else if (type == String.class) {
                arguments[i] = proxyClass.getName();
                hasName = true;
            } else if (type == int.class || type == Integer.class) {
                arguments[i] = accessFlags;
            } else if (type == Class[].class) {
                arguments[i] = interfaces;
            } else if (type == List.class) {
                arguments[i] = Arrays.asList(interfaces);
            } else if (type == Class.class) {
                arguments[i] = proxyClass;
            } else {
                return null;
            }
        }
        return hasName ? arguments : null;
    }

    private boolean openReflectPackage() {
        Instrumentation inst = instrumentation;
        if (inst == null) {
            return false;
        }
        try {
            Module base = Object.class.getModule();
            Module self = JdkProxyRegenerator.class.getModule();
            Map<String, Set<Module>> extraOpens = new HashMap<>();
            extraOpens.put("java.lang.reflect", Set.of(self));
            inst.redefineModule(base, Set.of(), Map.of(), extraOpens, Set.of(), Map.of());
            return true;
        } catch (Throwable t) {
            HotReloadLog.debug("cannot open java.lang.reflect for proxy regeneration: " + t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 重生成流程
    // ------------------------------------------------------------------

    /**
     * 对已成功重定义接口所影响的 JDK 代理类尝试重生成；所有异常在内部隔离。
     *
     * @param loadedClasses           重定义前采集的已加载类
     * @param redefinedClasses        本轮成功重定义的类（只处理其中的接口）
     * @param proxyInterfacesBefore   重定义前：代理类名 → 排序后的接口名列表
     * @param interfaceHierarchyBefore 重定义前：接口名 → 排序后的直接父接口名列表
     * @return 重生成成功/跳过/提示（hints 会进入 RedefinitionResult）
     */
    public Outcome regenerate(Class<?>[] loadedClasses,
                              Collection<Class<?>> redefinedClasses,
                              Map<String, List<String>> proxyInterfacesBefore,
                              Map<String, List<String>> interfaceHierarchyBefore) {
        List<String> regenerated = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> hints = new ArrayList<>();
        Set<String> redefinedInterfaceNames = new LinkedHashSet<>();
        if (redefinedClasses != null) {
            for (Class<?> cls : redefinedClasses) {
                if (cls != null && cls.isInterface()) {
                    redefinedInterfaceNames.add(cls.getName());
                }
            }
        }
        if (redefinedInterfaceNames.isEmpty() || loadedClasses == null) {
            return new Outcome(regenerated, skipped, hints);
        }
        boolean generatorAvailable = isProxyGeneratorAvailable();
        Set<String> handled = new HashSet<>();
        for (Class<?> candidate : loadedClasses) {
            if (!isAffectedProxy(candidate, redefinedInterfaceNames)) {
                continue;
            }
            String proxyName = candidate.getName();
            if (!handled.add(proxyName)) {
                continue;
            }
            try {
                List<String> currentInterfaces = interfaceNames(candidate.getInterfaces());
                List<String> beforeInterfaces = proxyInterfacesBefore != null
                        && proxyInterfacesBefore.containsKey(proxyName)
                        ? proxyInterfacesBefore.get(proxyName) : currentInterfaces;

                boolean hierarchyChanged = false;
                if (interfaceHierarchyBefore != null) {
                    for (Class<?> iface : candidate.getInterfaces()) {
                        List<String> beforeHierarchy = interfaceHierarchyBefore.get(iface.getName());
                        if (beforeHierarchy != null
                                && !interfaceSetsEqual(beforeHierarchy, interfaceNames(iface.getInterfaces()))) {
                            hierarchyChanged = true;
                            break;
                        }
                    }
                }
                Decision decision = hierarchyChanged
                        ? Decision.SKIP_INTERFACE_CHANGED
                        : decide(true, true, beforeInterfaces, currentInterfaces, generatorAvailable);
                if (decision == Decision.SKIP_INTERFACE_CHANGED) {
                    skipped.add(proxyName);
                    hints.add(proxyName + ": " + INTERFACE_CHANGED_HINT);
                    HotReloadLog.warn("proxy regeneration skipped for " + proxyName
                            + ": interface set changed, restart required");
                    continue;
                }
                if (decision != Decision.REGENERATE) {
                    skipped.add(proxyName);
                    hints.add(proxyName + ": " + GENERATOR_UNAVAILABLE_HINT);
                    HotReloadLog.warn("proxy regeneration skipped for " + proxyName + " (" + decision + ")");
                    continue;
                }

                byte[] generated = generateProxyBytes(candidate);
                if (generated == null) {
                    skipped.add(proxyName);
                    hints.add(proxyName + ": " + GENERATOR_UNAVAILABLE_HINT);
                    HotReloadLog.warn("proxy regeneration failed for " + proxyName
                            + ": ProxyGenerator unavailable or invocation rejected");
                    continue;
                }
                if (!isCompatibleGeneratedProxy(proxyName, currentInterfaces, generated)) {
                    skipped.add(proxyName);
                    hints.add(proxyName + ": 新生成的代理类名或接口集与原代理不一致，已跳过重定义，需要重启应用");
                    HotReloadLog.warn("proxy regeneration skipped for " + proxyName
                            + ": generated class name/interfaces mismatch");
                    continue;
                }
                if (instrumentation == null) {
                    skipped.add(proxyName);
                    hints.add(proxyName + ": " + GENERATOR_UNAVAILABLE_HINT);
                    HotReloadLog.warn("proxy regeneration skipped for " + proxyName + ": no Instrumentation");
                    continue;
                }
                instrumentation.redefineClasses(new ClassDefinition(candidate, generated));
                regenerated.add(proxyName);
                HotReloadLog.info("regenerated JDK proxy class " + proxyName
                        + " after interface redefinition");
            } catch (Throwable t) {
                skipped.add(proxyName);
                HotReloadLog.warn("proxy regeneration failed for " + proxyName + ": " + t, t);
            }
        }
        return new Outcome(regenerated, skipped, hints);
    }

    /**
     * 代理重生成判定结果。
     */
    public enum Decision {
        /** 可重生成并替换 */
        REGENERATE,
        /** 不是 JDK 动态代理类 */
        SKIP_NOT_PROXY,
        /** 代理接口与本次重定义接口无交集 */
        SKIP_NOT_AFFECTED,
        /** 接口集/接口层级发生变化，无法按旧结构 redefine */
        SKIP_INTERFACE_CHANGED,
        /** ProxyGenerator 不可用或受访问限制 */
        SKIP_GENERATOR_UNAVAILABLE
    }

    /**
     * 一轮代理重生成的结果。
     */
    public record Outcome(List<String> regenerated, List<String> skipped, List<String> hints) {
    }
}
