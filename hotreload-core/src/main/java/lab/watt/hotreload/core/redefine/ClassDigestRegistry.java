package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;

import java.io.IOException;
import java.lang.Module;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 记录类当前定义对应的字节码 SHA-256 摘要，并缓存类加载时的原始字节码。
 *
 * <p>作为 {@link ClassFileTransformer} 在类加载时记录 watch 根目录出处的类字节码摘要，供
 * {@link ClassRedefinitionEngine} 跳过整模块重编译后内容未变的类；Agent 自己重定义成功后也会更新摘要。
 * 任何其它方式触发的重定义（如调试器）会先忘记该类，保证下次变更不会被误判为未变。</p>
 *
 * <p>同时缓存类加载时收到的原始字节码（{@code classfileBuffer}，未插桩），供安全门与两阶段骨架
 * 读取真实旧字节——真实 IDE/Maven 重编译会原地覆盖 target/classes，直接读 resource 只能拿到新字节，
 * 导致安全门 diff 为空被绕过。重定义时 transform 也会回调但 {@code classBeingRedefined != null}，
 * 此时不缓存（该类已 forget）。</p>
 */
final class ClassDigestRegistry implements ClassFileTransformer {

    /** 旧字节缓存上限（防止无限增长）；用 LRU 淘汰最久未访问的类，而非整表清空。 */
    private static final int MAX_CACHED_BYTES = 2048;

    private final List<Path> watchRoots;
    /**
     * 类路径覆盖目录（hotreload.extra-classpath）：已加载类来自 jar/fat-jar/原始 classpath 时，
     * 覆盖目录存在同名 .class 则优先读取覆盖目录字节，避免被原 classpath 旧字节或 resource 读取误判为未变。
     */
    private final List<Path> overrideRoots;
    // ClassLoader -> 类名 -> 字节码摘要
    private final Map<ClassLoader, Map<String, byte[]>> digests = new WeakHashMap<>();
    // ClassLoader -> 类名 -> 类加载时原始字节码（旧字节，仅 watch 根类）
    private final Map<ClassLoader, Map<String, byte[]>> oldBytes = new WeakHashMap<>();
    // ClassLoader -> 类名 -> 全量非 JDK 类加载时原始字节码（不限 watch 根），供生成类读者扫描
    private final Map<ClassLoader, Map<String, byte[]>> loadedBytesCache = new WeakHashMap<>();
    private final MessageDigest sha256 = newSha256();

    ClassDigestRegistry(List<Path> watchRoots) {
        this(watchRoots, List.of());
    }

    ClassDigestRegistry(List<Path> watchRoots, List<Path> overrideRoots) {
        this.watchRoots = watchRoots;
        this.overrideRoots = overrideRoots == null ? List.of() : List.copyOf(overrideRoots);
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
     * 记录 Agent 重定义成功后的新字节码摘要，并把新字节回写为下一次的"旧字节"缓存。
     *
     * <p>回写旧字节是关键：重定义成功后该类磁盘文件已是新字节，下次热更（v2→v3）时
     * transform 不会再回调（类已加载），若不在这里回写，oldBytesOf 会返回 null，
     * 安全门/骨架只能读到 resource 上的 v3 新字节，导致 diff 为空被绕过。</p>
     */
    void record(Class<?> cls, byte[] bytes) {
        if (cls == null || cls.getClassLoader() == null || bytes == null) {
            return;
        }
        synchronized (digests) {
            digests.computeIfAbsent(cls.getClassLoader(), k -> new HashMap<>())
                    .put(cls.getName(), digest(bytes));
            // 回写旧字节缓存：以本次成功的新字节作为下一次的旧字节
            Map<String, byte[]> cached = oldBytes.computeIfAbsent(cls.getClassLoader(),
                    k -> new LruByteMap());
            cached.put(cls.getName(), bytes.clone());
        }
    }

    /**
     * 忘记类的摘要：重定义失败或被外部重定义后，下次变更必须重新提交。
     *
     * <p>不删除旧字节缓存：旧字节供本次重定义的安全门/骨架读取（redefine 前已读），
     * 重定义成功后由 {@link #record} 回写新字节覆盖；删除会导致下次重试拿不到旧字节。</p>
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

    /**
     * 返回类加载时缓存的原始字节码（真实旧字节）。
     *
     * <p>真实重编译会原地覆盖 target/classes，直接读 resource 只能拿到新字节；
     * transform 在类加载时收到的 {@code classfileBuffer} 是未插桩的原始字节，正是所需旧字节。
     * 拿不到时返回 {@code null}，调用方应 fail-closed 跳过。</p>
     */
    byte[] oldBytesOf(Class<?> cls) {
        if (cls == null || cls.getClassLoader() == null) {
            return null;
        }
        synchronized (digests) {
            Map<String, byte[]> bytes = oldBytes.get(cls.getClassLoader());
            return bytes == null ? null : bytes.get(cls.getName());
        }
    }

    /**
     * 返回已加载类的原始字节（优先 oldBytes：重定义后已回写新字节，语义正确；回退全量缓存）。
     *
     * <p>供安全门/读者分析读取生成类（CGLIB/代理）字节——这类类不在 watch 根目录，
     * oldBytes 不缓存，但全量 loadedBytesCache 在类加载时缓存。watch 根类优先走 oldBytes
     * （重定义后语义正确），生成类回退 loadedBytesCache。拿不到返回 {@code null}。</p>
     */
    byte[] loadedBytesOf(Class<?> cls) {
        if (cls == null || cls.getClassLoader() == null) {
            return null;
        }
        synchronized (digests) {
            Map<String, byte[]> bytes = oldBytes.get(cls.getClassLoader());
            if (bytes != null) {
                byte[] cached = bytes.get(cls.getName());
                if (cached != null) {
                    return cached;
                }
            }
            bytes = loadedBytesCache.get(cls.getClassLoader());
            return bytes == null ? null : bytes.get(cls.getName());
        }
    }

    /**
     * 读取类路径覆盖目录中的类字节（override 优先）：已加载类来自 jar/fat-jar/原始 classpath 时，
     * 覆盖目录存在同名 .class 则优先返回覆盖目录字节，供引擎/安全门/摘要判断读取"当前生效"字节，
     * 避免被原 classpath 旧字节或 classloader resource 读取误判为未变。
     *
     * @param internalOrRelative 类内部名（'/' 分隔）或相对 .class 路径；自动补全 .class 后缀
     * @return 覆盖目录字节；覆盖目录无该文件时返回 {@code null}（由调用方回退 watch 根 / resource）
     */
    byte[] overrideBytesOf(String internalOrRelative) {
        if (internalOrRelative == null || overrideRoots.isEmpty()) {
            return null;
        }
        String relative = internalOrRelative.endsWith(".class")
                ? internalOrRelative
                : internalOrRelative.replace('.', '/') + ".class";
        for (Path root : overrideRoots) {
            Path candidate = root.resolve(relative);
            if (Files.isRegularFile(candidate)) {
                try {
                    return Files.readAllBytes(candidate);
                } catch (IOException e) {
                    HotReloadLog.warn("cannot read override class file " + candidate + ": " + e);
                }
            }
        }
        return null;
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
        if (loader == null || classfileBuffer == null) {
            return null;
        }
        // 缓存生成/匿名类（含 $$ 或 $ 的 CGLIB/代理类）和 watch 根类的原始字节（不限 watch 根）：
        // 生成类不在 watch 根目录但读者分析仍需扫描其引用；jar 依赖类不缓存（减少内存/分配开销，
        // 不可读时由 RemovedMemberReaders 按归属 fail-closed 处理）。有界 LRU，ClassLoader 弱引用。
        // JDK 平台类（java/javax/jdk/sun/com.sun）跳过。
        boolean isGenerated = className.contains("$$") || className.contains("$");
        if (!isStandardLibraryClass(className) && (isGenerated || isWatchedLocation(protectionDomain))) {
            synchronized (digests) {
                Map<String, byte[]> cached = loadedBytesCache.computeIfAbsent(loader, k -> new LruByteMap());
                cached.put(className.replace('/', '.'), classfileBuffer.clone());
            }
        }
        if (!isWatchedLocation(protectionDomain)) {
            return null;
        }
        synchronized (digests) {
            digests.computeIfAbsent(loader, k -> new HashMap<>())
                    .put(className.replace('/', '.'), digest(classfileBuffer));
            // 缓存类加载时的原始字节（旧字节），供安全门/骨架读取真实旧字节；LRU 淘汰最久未访问
            Map<String, byte[]> cached = oldBytes.computeIfAbsent(loader, k -> new LruByteMap());
            cached.put(className.replace('/', '.'), classfileBuffer.clone());
        }
        return null;
    }

    /**
     * 判断内部名（'/' 分隔）是否为 JDK 平台类，命中则不缓存字节。
     * 与 StructuralChangeSafetyGate.isStandardLibraryClass、RemovedMemberScanner.isPlatformInternalName 一致。
     */
    private static boolean isStandardLibraryClass(String internalName) {
        if (internalName == null) {
            return true;
        }
        return internalName.startsWith("java/") || internalName.startsWith("javax/")
                || internalName.startsWith("jdk/") || internalName.startsWith("sun/")
                || internalName.startsWith("com/sun/");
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

    /**
     * LRU 字节缓存：按访问顺序淘汰最久未访问的类，达到上限时移除最老的，
     * 而非整表清空（避免早期业务类的旧字节被清掉导致安全门失效）。
     */
    private static final class LruByteMap extends LinkedHashMap<String, byte[]> {
        LruByteMap() {
            super(16, 0.75f, true);
        }

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            return size() > MAX_CACHED_BYTES;
        }
    }
}
