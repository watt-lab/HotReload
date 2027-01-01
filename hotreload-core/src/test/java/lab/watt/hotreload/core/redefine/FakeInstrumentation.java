package lab.watt.hotreload.core.redefine;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 测试辅助：用动态代理实现最小 {@link Instrumentation} stub，不加载真实 agent；
 * 记录 {@code redefineClasses} 提交的类定义，并可按需模拟拒绝重定义。
 */
final class FakeInstrumentation {

    private final Class<?>[] loadedClasses;
    private final List<ClassDefinition> definitions = new ArrayList<>();
    private final List<ClassFileTransformer> transformers = new ArrayList<>();
    private boolean modifiable = true;
    private boolean redefineThrows;
    private int failOnCall = -1;
    private Class<?> failOnClass;
    private final Set<Class<?>> nonModifiableClasses = new HashSet<>();
    private int callCount;

    FakeInstrumentation(Class<?>... loadedClasses) {
        this.loadedClasses = loadedClasses;
    }

    FakeInstrumentation modifiable(boolean value) {
        this.modifiable = value;
        return this;
    }

    FakeInstrumentation redefineThrows(boolean value) {
        this.redefineThrows = value;
        return this;
    }

    /** 指定第 N 次（1 基）redefineClasses 调用抛出，模拟 Phase C 失败等场景。 */
    FakeInstrumentation failOnCall(int callIndex) {
        this.failOnCall = callIndex;
        return this;
    }

    /** 指定包含该 Class 的定义提交时抛出（无论批量还是逐个重试），模拟多 ClassLoader 部分失败。 */
    FakeInstrumentation failOnClass(Class<?> cls) {
        this.failOnClass = cls;
        return this;
    }

    /** 指定该 Class 不可重定义（isModifiableClass 返回 false），模拟单阶段原子组整组预中止。 */
    FakeInstrumentation nonModifiable(Class<?> cls) {
        this.nonModifiableClasses.add(cls);
        return this;
    }

    List<ClassDefinition> definitions() {
        return definitions;
    }

    /** redefineClasses 被调用的总次数（测试断言空 Phase A 时零调用）。 */
    int callCount() {
        return callCount;
    }

    /**
     * 模拟 JVM 在类加载/重定义时回调已注册的 {@link ClassFileTransformer}。
     */
    void fireTransform(ClassLoader loader, String internalName, Class<?> classBeingRedefined,
                       ProtectionDomain protectionDomain, byte[] bytes) {
        for (ClassFileTransformer transformer : transformers) {
            try {
                transformer.transform(loader, internalName, classBeingRedefined, protectionDomain, bytes);
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    Instrumentation proxy() {
        return (Instrumentation) Proxy.newProxyInstance(Instrumentation.class.getClassLoader(),
                new Class<?>[]{Instrumentation.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getAllLoadedClasses":
                            return loadedClasses;
                        case "isModifiableClass":
                            if (args != null && args.length > 0 && args[0] instanceof Class<?> cls
                                    && nonModifiableClasses.contains(cls)) {
                                return false;
                            }
                            return modifiable;
                        case "addTransformer":
                            transformers.add((ClassFileTransformer) args[0]);
                            return null;
                        case "removeTransformer":
                            return true;
                        case "redefineClasses":
                            callCount++;
                            Object[] defs = (Object[]) args[0];
                            if (redefineThrows || callCount == failOnCall
                                    || (failOnClass != null && containsClass(defs, failOnClass))) {
                                throw new UnsupportedOperationException("redefine failed (fake) call=" + callCount);
                            }
                            for (Object item : defs) {
                                definitions.add((ClassDefinition) item);
                            }
                            return null;
                        case "redefineModule":
                            return null;
                        case "isRetransformClassesSupported":
                        case "isRedefineClassesSupported":
                        case "isNativeMethodPrefixSupported":
                            return true;
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    private static boolean containsClass(Object[] definitions, Class<?> cls) {
        if (definitions == null) {
            return false;
        }
        for (Object item : definitions) {
            if (item instanceof ClassDefinition definition && definition.getDefinitionClass() == cls) {
                return true;
            }
        }
        return false;
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == char.class) {
            return (char) 0;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        return null;
    }
}
