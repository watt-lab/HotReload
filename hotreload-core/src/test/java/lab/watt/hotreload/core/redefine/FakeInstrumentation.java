package lab.watt.hotreload.core.redefine;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;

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

    List<ClassDefinition> definitions() {
        return definitions;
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
                            return modifiable;
                        case "addTransformer":
                            transformers.add((ClassFileTransformer) args[0]);
                            return null;
                        case "removeTransformer":
                            return true;
                        case "redefineClasses":
                            if (redefineThrows) {
                                throw new UnsupportedOperationException("redefine failed (fake)");
                            }
                            for (Object item : (Object[]) args[0]) {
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
