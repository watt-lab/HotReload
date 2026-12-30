package lab.watt.hotreload.core.deps;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.jar.JarFile;

/**
 * 测试辅助：用动态代理实现最小 {@link Instrumentation} stub，不真正改动 system class loader 搜索路径；
 * 记录 {@code appendToSystemClassLoaderSearch} 的调用次数与收到的 JarFile，并可按整体或指定文件名模拟抛出
 * {@link UnsupportedOperationException}。调用方在测试结束后需调用 {@link #closeAll()} 关闭被记录的 JarFile，
 * 否则 Windows 下临时目录无法删除。
 */
final class StubInstrumentation {

    private final List<JarFile> appendedJars = Collections.synchronizedList(new ArrayList<>());
    private final List<String> appendedNames = Collections.synchronizedList(new ArrayList<>());
    private int attempts;
    private boolean unsupportedAll;
    private String unsupportedFileName;

    StubInstrumentation unsupportedAll() {
        this.unsupportedAll = true;
        return this;
    }

    StubInstrumentation unsupportedFor(String fileName) {
        this.unsupportedFileName = fileName;
        return this;
    }

    Instrumentation proxy() {
        return (Instrumentation) Proxy.newProxyInstance(Instrumentation.class.getClassLoader(),
                new Class<?>[]{Instrumentation.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "appendToSystemClassLoaderSearch":
                            return append((JarFile) args[0]);
                        case "isRetransformClassesSupported":
                        case "isRedefineClassesSupported":
                        case "isNativeMethodPrefixSupported":
                        case "isModifiableClass":
                            return false;
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    private synchronized Object append(JarFile jar) {
        attempts++;
        String fileName = Path.of(jar.getName()).getFileName().toString();
        if (unsupportedAll || (unsupportedFileName != null && unsupportedFileName.equals(fileName))) {
            throw new UnsupportedOperationException("appendToSystemClassLoaderSearch not supported (stub)");
        }
        appendedJars.add(jar);
        appendedNames.add(fileName);
        return null;
    }

    /**
     * 调用 appendToSystemClassLoaderSearch 的总次数（含抛出 UnsupportedOperationException 的失败调用）。
     */
    synchronized int attemptCount() {
        return attempts;
    }

    /**
     * 成功被 stub 记录（即「已追加」）的 jar 数量。
     */
    int appendCount() {
        return appendedJars.size();
    }

    /**
     * 成功被 stub 记录的 jar 文件名（不含目录），按调用顺序排列的副本。
     */
    List<String> appendedNames() {
        synchronized (appendedNames) {
            return List.copyOf(appendedNames);
        }
    }

    /**
     * 关闭并清空 stub 记录的所有 JarFile（模拟 JVM 退出释放句柄）。
     */
    void closeAll() {
        synchronized (appendedJars) {
            for (JarFile jar : appendedJars) {
                try {
                    jar.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
            appendedJars.clear();
        }
        appendedNames.clear();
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
