package lab.watt.hotreload.core.restart;

import lab.watt.hotreload.core.HotReloadLog;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * 应用内快速重启（Fast Restart）使用的类加载器。
 *
 * <p>对 watch roots（通常是 {@code target/classes}、{@code build/classes} 等应用输出目录）中的类与资源
 * 采用 child-first：先由本加载器从目录读取 {@code .class} 字节并 {@code defineClass}，目录中找不到时再委派
 * parent（原应用类加载器）；watch roots 之外的类与资源全部委派 parent。</p>
 *
 * <p>在 {@code java -jar}（含 Spring Boot fat-jar）快速重启中，本加载器作为新主线程的 TCCL；主类（如
 * {@code JarLauncher}）由 parent/system loader 加载，新应用类由启动器基于重建后的 jar 新建的
 * {@code LaunchedClassLoader} 读取，而不是由本加载器从 jar 中读取。</p>
 *
 * <p>限制：</p>
 * <ul>
 *   <li>仅覆盖目录形态的输出目录；依赖 jar 内的类仍由 parent 加载，无法替换 jar 内旧类。</li>
 *   <li>旧加载器及其类实例、静态状态可能被残留的非 daemon 线程、ThreadLocal、JDK 全局缓存引用，
 *       导致旧类加载器无法被 GC（类加载器泄漏）。</li>
 *   <li>重启后新旧加载器中可能同时存在同名 Class，依赖 Instrumentation 的类重定义需自行处理多版本。</li>
 *   <li>{@code java.*} 等 JDK 包永远委派 parent，不允许由本加载器定义。</li>
 * </ul>
 */
public final class RestartClassLoader extends URLClassLoader {

    static {
        // 按类名细粒度加锁，避免并发加载不同类时相互阻塞
        registerAsParallelCapable();
    }

    private static final String[] RESTRICTED_PREFIXES = {
            "java.", "javax.", "jdk.", "sun.", "com.sun.", "org.w3c.", "org.xml."
    };

    private final List<Path> watchRoots;
    private final ClassLoader parentLoader;

    /**
     * @param watchRoots 需要 child-first 加载的目录（应用输出目录）；null/空表示全部委派 parent
     * @param parent     原应用类加载器（默认传 {@link ClassLoader#getSystemClassLoader()}），为 null 时回退系统类加载器
     */
    public RestartClassLoader(List<Path> watchRoots, ClassLoader parent) {
        super(toUrls(watchRoots), resolveParent(parent));
        this.parentLoader = getParent();
        List<Path> normalized = new ArrayList<>();
        if (watchRoots != null) {
            for (Path root : watchRoots) {
                if (root != null) {
                    normalized.add(root.toAbsolutePath().normalize());
                }
            }
        }
        this.watchRoots = List.copyOf(normalized);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (isRestrictedPackage(name)) {
            return parentLoader.loadClass(name);
        }
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded != null) {
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
            if (isWatchRootClass(name)) {
                try {
                    Class<?> defined = findClass(name);
                    if (resolve) {
                        resolveClass(defined);
                    }
                    return defined;
                } catch (ClassNotFoundException e) {
                    HotReloadLog.debug("class " + name + " not found under watch roots, delegating to parent");
                } catch (LinkageError e) {
                    // 重复定义场景：若本加载器已经定义过同名类则复用，否则交由上层处理
                    Class<?> again = findLoadedClass(name);
                    if (again != null) {
                        if (resolve) {
                            resolveClass(again);
                        }
                        return again;
                    }
                    HotReloadLog.warn("failed to define class " + name + " from watch roots: " + e, e);
                    throw e;
                }
            }
            return parentLoader.loadClass(name);
        }
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        Path file = locateFile(name.replace('.', '/') + ".class", false);
        if (file == null) {
            throw new ClassNotFoundException(name);
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            return defineClass(name, bytes, 0, bytes.length);
        } catch (IOException e) {
            throw new ClassNotFoundException(name + " (cannot read " + file + ")", e);
        }
    }

    @Override
    public URL getResource(String name) {
        URL own = findResource(name);
        if (own != null) {
            return own;
        }
        return parentLoader.getResource(name);
    }

    @Override
    public Enumeration<URL> getResources(String name) throws IOException {
        List<URL> urls = new ArrayList<>();
        collectOwnResources(name, urls);
        Enumeration<URL> parentResources = parentLoader.getResources(name);
        while (parentResources.hasMoreElements()) {
            urls.add(parentResources.nextElement());
        }
        return Collections.enumeration(urls);
    }

    @Override
    public URL findResource(String name) {
        Path file = locateFile(name, true);
        if (file == null) {
            return null;
        }
        try {
            return file.toUri().toURL();
        } catch (MalformedURLException e) {
            return null;
        }
    }

    @Override
    public Enumeration<URL> findResources(String name) throws IOException {
        List<URL> urls = new ArrayList<>();
        collectOwnResources(name, urls);
        return Collections.enumeration(urls);
    }

    private void collectOwnResources(String name, List<URL> urls) {
        if (name == null || name.isEmpty()) {
            return;
        }
        String normalized = name.replace('\\', '/');
        if (isUnsafeRelativePath(normalized)) {
            return;
        }
        for (Path root : watchRoots) {
            Path candidate = resolveInsideRoot(root, normalized);
            if (candidate != null && Files.exists(candidate)) {
                try {
                    urls.add(candidate.toUri().toURL());
                } catch (MalformedURLException ignored) {
                    // 跳过非法 URL
                }
            }
        }
    }

    private boolean isWatchRootClass(String name) {
        String resource = name.replace('.', '/') + ".class";
        return locateFile(resource, false) != null;
    }

    private Path locateFile(String resourceName, boolean allowDirectory) {
        if (resourceName == null || resourceName.isEmpty()) {
            return null;
        }
        String normalized = resourceName.replace('\\', '/');
        if (isUnsafeRelativePath(normalized)) {
            return null;
        }
        for (Path root : watchRoots) {
            Path candidate = resolveInsideRoot(root, normalized);
            if (candidate == null) {
                continue;
            }
            if (allowDirectory ? Files.exists(candidate) : Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isUnsafeRelativePath(String normalized) {
        return normalized.startsWith("/")
                || normalized.equals("..")
                || normalized.startsWith("../")
                || normalized.contains("/../")
                || normalized.endsWith("/..");
    }

    private static Path resolveInsideRoot(Path root, String relative) {
        try {
            Path candidate = root.resolve(relative).normalize();
            return candidate.startsWith(root) ? candidate : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean isRestrictedPackage(String name) {
        for (String prefix : RESTRICTED_PREFIXES) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static URL[] toUrls(List<Path> watchRoots) {
        if (watchRoots == null || watchRoots.isEmpty()) {
            return new URL[0];
        }
        List<URL> urls = new ArrayList<>();
        for (Path root : watchRoots) {
            if (root == null) {
                continue;
            }
            try {
                urls.add(root.toAbsolutePath().normalize().toUri().toURL());
            } catch (MalformedURLException e) {
                HotReloadLog.warn("invalid watch root URL: " + root);
            }
        }
        return urls.toArray(new URL[0]);
    }

    private static ClassLoader resolveParent(ClassLoader parent) {
        if (parent != null) {
            return parent;
        }
        ClassLoader system = ClassLoader.getSystemClassLoader();
        return system != null ? system : ClassLoader.getPlatformClassLoader();
    }
}
