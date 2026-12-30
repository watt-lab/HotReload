package lab.watt.hotreload.core.redefine;

import java.lang.Module;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.net.URL;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 记录类当前定义对应的字节码 SHA-256 摘要。
 *
 * <p>作为 {@link ClassFileTransformer} 在类加载时记录 watch 根目录出处的类字节码摘要，供
 * {@link ClassRedefinitionEngine} 跳过整模块重编译后内容未变的类；Agent 自己重定义成功后也会更新摘要。
 * 任何其它方式触发的重定义（如调试器）会先忘记该类，保证下次变更不会被误判为未变。</p>
 */
final class ClassDigestRegistry implements ClassFileTransformer {

    private final List<Path> watchRoots;
    // ClassLoader -> 类名 -> 字节码摘要
    private final Map<ClassLoader, Map<String, byte[]>> digests = new WeakHashMap<>();
    private final MessageDigest sha256 = newSha256();

    ClassDigestRegistry(List<Path> watchRoots) {
        this.watchRoots = watchRoots;
    }

    /**
     * 类的当前定义是否就是给定字节码。
     */
    boolean isCurrent(Class<?> cls, byte[] bytes) {
        if (cls == null || cls.getClassLoader() == null || bytes == null) {
            return false;
        }
        byte[] digest = digest(bytes);
        synchronized (digests) {
            Map<String, byte[]> classes = digests.get(cls.getClassLoader());
            return classes != null && Arrays.equals(classes.get(cls.getName()), digest);
        }
    }

    /**
     * 记录 Agent 重定义成功后的新字节码摘要。
     */
    void record(Class<?> cls, byte[] bytes) {
        if (cls == null || cls.getClassLoader() == null || bytes == null) {
            return;
        }
        synchronized (digests) {
            digests.computeIfAbsent(cls.getClassLoader(), k -> new HashMap<>())
                    .put(cls.getName(), digest(bytes));
        }
    }

    /**
     * 忘记类的摘要：重定义失败或被外部重定义后，下次变更必须重新提交。
     */
    void forget(Class<?> cls) {
        if (cls == null || cls.getClassLoader() == null) {
            return;
        }
        synchronized (digests) {
            Map<String, byte[]> classes = digests.get(cls.getClassLoader());
            if (classes != null) {
                classes.remove(cls.getName());
            }
        }
    }

    @Override
    public byte[] transform(Module module, ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer)
            throws IllegalClassFormatException {
        return transform(loader, className, classBeingRedefined, protectionDomain, classfileBuffer);
    }

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer)
            throws IllegalClassFormatException {
        if (className == null) {
            return null;
        }
        if (classBeingRedefined != null) {
            // JVM 在真正重定义前会回调 transformer：先忘记，由 Agent 成功后重新记录
            forget(classBeingRedefined);
            return null;
        }
        if (loader == null || classfileBuffer == null || !isWatchedLocation(protectionDomain)) {
            return null;
        }
        synchronized (digests) {
            digests.computeIfAbsent(loader, k -> new HashMap<>())
                    .put(className.replace('/', '.'), digest(classfileBuffer));
        }
        return null;
    }

    private boolean isWatchedLocation(ProtectionDomain protectionDomain) {
        if (protectionDomain == null) {
            return false;
        }
        CodeSource source = protectionDomain.getCodeSource();
        URL location = source == null ? null : source.getLocation();
        if (location == null || !"file".equalsIgnoreCase(location.getProtocol())) {
            return false;
        }
        try {
            Path path = Paths.get(location.toURI()).toAbsolutePath().normalize();
            boolean directoryUrl = location.getPath().endsWith("/");
            for (Path root : watchRoots) {
                if (path.equals(root) || (directoryUrl && path.startsWith(root))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 非法 URL 或路径忽略
        }
        return false;
    }

    private byte[] digest(byte[] bytes) {
        synchronized (sha256) {
            return sha256.digest(bytes);
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
