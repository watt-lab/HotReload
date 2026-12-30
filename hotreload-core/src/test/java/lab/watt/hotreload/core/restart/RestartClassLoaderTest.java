package lab.watt.hotreload.core.restart;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RestartClassLoader} 测试：验证 watch roots 内类/资源 child-first、其余委派 parent、
 * 重复加载同一类不抛 LinkageError、JDK 类仍由 bootstrap 加载。
 */
class RestartClassLoaderTest {

    @TempDir
    Path tempDir;

    @Test
    void loadsClassesFromWatchRootsChildFirst() throws Exception {
        Path watchRoot = Files.createDirectories(tempDir.resolve("watch"));
        Path parentDir = Files.createDirectories(tempDir.resolve("parent"));
        String sharedClass = "smoke.SharedTarget";
        RestartTestCompiler.compile(tempDir.resolve("src-child"), watchRoot, sharedClass, """
                package smoke;
                public class SharedTarget {
                    public static String origin() {
                        return "child";
                    }
                }
                """);
        RestartTestCompiler.compile(tempDir.resolve("src-parent"), parentDir, sharedClass, """
                package smoke;
                public class SharedTarget {
                    public static String origin() {
                        return "parent";
                    }
                }
                """);
        String parentOnly = "smoke.ParentOnly";
        RestartTestCompiler.compile(tempDir.resolve("src-parent-only"), parentDir, parentOnly, """
                package smoke;
                public class ParentOnly {
                    public static String origin() {
                        return "parent-only";
                    }
                }
                """);

        try (URLClassLoader parent = new URLClassLoader(new URL[]{parentDir.toUri().toURL()},
                getClass().getClassLoader());
             RestartClassLoader loader = new RestartClassLoader(List.of(watchRoot), parent)) {
            // watch root 中存在同名类时 child-first：由 RestartClassLoader 定义并返回新版本
            Class<?> childCls = loader.loadClass(sharedClass);
            assertSame(loader, childCls.getClassLoader());
            assertEquals("child", childCls.getMethod("origin").invoke(null));

            // 重复加载同一类：返回同一个 Class，不抛 LinkageError
            assertSame(childCls, loader.loadClass(sharedClass));

            // watch root 中不存在：委派 parent
            Class<?> parentCls = loader.loadClass(parentOnly);
            assertSame(parent, parentCls.getClassLoader());
            assertEquals("parent-only", parentCls.getMethod("origin").invoke(null));

            // JDK 类仍由 bootstrap 加载
            assertNull(loader.loadClass("java.lang.String").getClassLoader());
        }
    }

    @Test
    void resourcesPreferWatchRootsAndFallbackToParent() throws Exception {
        Path watchRoot = Files.createDirectories(tempDir.resolve("watch-res"));
        Path parentDir = Files.createDirectories(tempDir.resolve("parent-res"));
        Path ownResource = watchRoot.resolve("config/app.properties");
        Files.createDirectories(ownResource.getParent());
        Files.writeString(ownResource, "source=watch");
        Path parentResource = parentDir.resolve("config/app.properties");
        Files.createDirectories(parentResource.getParent());
        Files.writeString(parentResource, "source=parent");
        Files.writeString(parentDir.resolve("parent-only.txt"), "parent-only");

        try (URLClassLoader parent = new URLClassLoader(new URL[]{parentDir.toUri().toURL()},
                getClass().getClassLoader());
             RestartClassLoader loader = new RestartClassLoader(List.of(watchRoot), parent)) {
            URL own = loader.getResource("config/app.properties");
            assertNotNull(own);
            assertEquals(ownResource.toAbsolutePath().normalize(),
                    Path.of(own.toURI()).toAbsolutePath().normalize());
            assertTrue(Files.readString(Path.of(own.toURI())).contains("watch"));

            List<URL> all = new ArrayList<>();
            Enumeration<URL> resources = loader.getResources("config/app.properties");
            while (resources.hasMoreElements()) {
                all.add(resources.nextElement());
            }
            assertEquals(2, all.size());
            assertEquals(ownResource.toAbsolutePath().normalize(),
                    Path.of(all.get(0).toURI()).toAbsolutePath().normalize());

            URL parentOnly = loader.getResource("parent-only.txt");
            assertNotNull(parentOnly);
            assertTrue(Files.readString(Path.of(parentOnly.toURI())).contains("parent-only"));

            assertNull(loader.getResource("missing/no-such-resource.txt"));
        }
    }

    @Test
    void emptyWatchRootsDelegateEverythingToParent() throws Exception {
        Path parentDir = Files.createDirectories(tempDir.resolve("parent-empty"));
        String className = "smoke.EmptyRootTarget";
        RestartTestCompiler.compile(tempDir.resolve("src-empty"), parentDir, className, """
                package smoke;
                public class EmptyRootTarget {
                    public static String origin() {
                        return "parent";
                    }
                }
                """);
        try (URLClassLoader parent = new URLClassLoader(new URL[]{parentDir.toUri().toURL()},
                getClass().getClassLoader());
             RestartClassLoader loader = new RestartClassLoader(List.of(), parent)) {
            Class<?> cls = loader.loadClass(className);
            assertSame(parent, cls.getClassLoader());
            assertEquals("parent", cls.getMethod("origin").invoke(null));
        }
    }
}
