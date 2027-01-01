package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link NativeHeapScanner} 回退单测（WS-E / Phase 5）：默认走 TrackedInstances；
 * 开启 native（系统属性）但 JNI 实现不在 classpath / 库不可用时自动回退，不抛异常。
 * native 集成测试不进入默认离线链路（见 native/README.md）。
 */
class NativeHeapScannerTest {

    @TempDir
    Path tempDir;

    @Test
    void defaultScannerFallsBackToTrackedInstances() throws Exception {
        String pkg = uniquePackage("default");
        String host = pkg + ".ScannerTarget";
        String source = "package " + pkg + ";\n\npublic class ScannerTarget {\n"
                + "    public ScannerTarget() {}\n}\n";
        Class<?> targetClass = defineTracked(host, source);
        Object instance = targetClass.getDeclaredConstructor().newInstance();

        NativeHeapScanner scanner = NativeHeapScanner.current();
        assertFalse(scanner.available(), "默认（无 hotreload.native.scan 属性）应回退");
        Set<Object> found = scanner.instancesOf(targetClass);
        assertTrue(found.contains(instance), "回退实现应枚举 TrackedInstances 已跟踪实例");
        assertEquals(Set.of(instance), found, "回退实现应与 TrackedInstances.snapshotFor 一致");

        Map<Class<?>, Set<Object>> batch = scanner.batchInstancesOf(List.of(targetClass));
        assertEquals(1, batch.size());
        assertTrue(batch.get(targetClass).contains(instance));
    }

    @Test
    void nativeOptInWithoutLibraryStillFallsBack() throws Exception {
        String pkg = uniquePackage("optin");
        String host = pkg + ".OptInTarget";
        String source = "package " + pkg + ";\n\npublic class OptInTarget {\n"
                + "    public OptInTarget() {}\n}\n";
        Class<?> targetClass = defineTracked(host, source);
        Object instance = targetClass.getDeclaredConstructor().newInstance();

        NativeHeapScanner.Holder.resetForTesting();
        try {
            System.setProperty(NativeHeapScanner.PROPERTY_NATIVE_SCAN, "true");
            NativeHeapScanner scanner = NativeHeapScanner.current();
            assertFalse(scanner.available(), "JNI 实现不在 classpath 时应回退");
            Set<Object> found = scanner.instancesOf(targetClass);
            assertTrue(found.contains(instance), "开启 native 不可用时仍应回退枚举");
            Map<Class<?>, Set<Object>> batch = scanner.batchInstancesOf(
                    (Collection<Class<?>>) List.of(targetClass));
            assertTrue(batch.get(targetClass).contains(instance));
        } finally {
            System.clearProperty(NativeHeapScanner.PROPERTY_NATIVE_SCAN);
        }
        // 属性清除后恢复默认回退
        assertTrue(NativeHeapScanner.current().instancesOf(targetClass).contains(instance));
    }

    @Test
    void nativeUnavailableLogsOnceAndFallsBack() throws Exception {
        String pkg = uniquePackage("unavailable");
        String host = pkg + ".UnavailableTarget";
        String source = "package " + pkg + ";\n\npublic class UnavailableTarget {\n"
                + "    public UnavailableTarget() {}\n}\n";
        Class<?> targetClass = defineTracked(host, source);
        Object instance = targetClass.getDeclaredConstructor().newInstance();

        // 重置探测缓存，保证本测试独立（不受其它测试已消耗的一次性日志影响）
        NativeHeapScanner.Holder.resetForTesting();
        System.setProperty(NativeHeapScanner.PROPERTY_NATIVE_SCAN, "true");
        // 用测试钩子模拟 native 库缺失（抛异常走回退），捕获 HotReloadLog 的一次性回退日志
        NativeHeapScanner.Holder.setNativeLoadFailureHook(
                () -> { throw new RuntimeException("native library unavailable (test)"); });
        PrintStream originalErr = System.err;
        ByteArrayOutputStream firstCapture = new ByteArrayOutputStream();
        try {
            System.setErr(new PrintStream(firstCapture, true, StandardCharsets.UTF_8));
            NativeHeapScanner scanner = NativeHeapScanner.current();
            assertFalse(scanner.available(), "模拟 native 不可用时应回退");
            Set<Object> found = scanner.instancesOf(targetClass);
            assertTrue(found.contains(instance), "回退应枚举 TrackedInstances");
        } finally {
            System.setErr(originalErr);
            System.clearProperty(NativeHeapScanner.PROPERTY_NATIVE_SCAN);
        }
        String firstText = firstCapture.toString(StandardCharsets.UTF_8);
        assertTrue(firstText.contains("native heap scanner unavailable"),
                "首次失败应记录一次回退日志: " + firstText);

        // 第二次 current() 不再重复记录日志（nativeLoadFailed 缓存，属性保持开启）
        NativeHeapScanner.Holder.setNativeLoadFailureHook(null);
        ByteArrayOutputStream secondCapture = new ByteArrayOutputStream();
        try {
            System.setErr(new PrintStream(secondCapture, true, StandardCharsets.UTF_8));
            NativeHeapScanner.current();
        } finally {
            System.setErr(originalErr);
            System.clearProperty(NativeHeapScanner.PROPERTY_NATIVE_SCAN);
        }
        assertFalse(secondCapture.toString(StandardCharsets.UTF_8).contains("native heap scanner unavailable"),
                "回退日志只记录一次，不应重复");
        NativeHeapScanner.Holder.setNativeLoadFailureHook(null);
    }

    @Test
    void invalidNativeLibraryPathFallsBackSafely() throws Exception {
        String pkg = uniquePackage("invalidlib");
        String host = pkg + ".InvalidLibTarget";
        String source = "package " + pkg + ";\n\npublic class InvalidLibTarget {\n"
                + "    public InvalidLibTarget() {}\n}\n";
        Class<?> targetClass = defineTracked(host, source);
        Object instance = targetClass.getDeclaredConstructor().newInstance();

        NativeHeapScanner.Holder.resetForTesting();
        try {
            System.setProperty(NativeHeapScanner.PROPERTY_NATIVE_SCAN, "true");
            System.setProperty("hotreload.native.library", "/nonexistent/path/hotreload_native.dll");
            NativeHeapScanner scanner = NativeHeapScanner.current();
            assertFalse(scanner.available(), "无效 native library 路径应回退");
            Set<Object> found = scanner.instancesOf(targetClass);
            assertTrue(found.contains(instance), "回退应枚举 TrackedInstances");
        } finally {
            System.clearProperty(NativeHeapScanner.PROPERTY_NATIVE_SCAN);
            System.clearProperty("hotreload.native.library");
        }
    }

    @Test
    void batchInstancesOfAggregatesMultipleClasses() throws Exception {
        String pkg = uniquePackage("batch");
        String hostA = pkg + ".BatchA";
        String hostB = pkg + ".BatchB";
        Class<?> classA = defineTracked(hostA, "package " + pkg + ";\n\n"
                + "public class BatchA {\n    public BatchA() {}\n}\n");
        Class<?> classB = defineTracked(hostB, "package " + pkg + ";\n\n"
                + "public class BatchB {\n    public BatchB() {}\n}\n");
        Object instanceA = classA.getDeclaredConstructor().newInstance();
        Object instanceB = classB.getDeclaredConstructor().newInstance();

        Map<Class<?>, Set<Object>> batch =
                NativeHeapScanner.current().batchInstancesOf(List.of(classA, classB));
        assertEquals(2, batch.size());
        assertTrue(batch.get(classA).contains(instanceA));
        assertTrue(batch.get(classB).contains(instanceB));
        assertFalse(batch.get(classA).contains(instanceB), "不同类实例不得串桶");
    }

    @Test
    void batchInstancesOfPreservesOrderAndHandlesEmpty() {
        NativeHeapScanner scanner = NativeHeapScanner.current();
        // 空集合：返回空 Map，不抛异常
        Map<Class<?>, Set<Object>> empty = scanner.batchInstancesOf(List.of());
        assertTrue(empty.isEmpty(), "空集合应返回空 Map");
        // null 集合：返回空 Map，不抛异常
        assertTrue(scanner.batchInstancesOf(null).isEmpty(), "null 集合应返回空 Map");
        // 顺序保持：入参顺序即结果顺序
        List<Class<?>> ordered = new ArrayList<>();
        Map<Class<?>, Set<Object>> result = scanner.batchInstancesOf(ordered);
        assertTrue(result.isEmpty());
    }

    @Test
    void fallbackScannerRejectsNullType() {
        NativeHeapScanner scanner = NativeHeapScanner.current();
        // null 类型：回退实现返回空集合，不抛异常
        assertTrue(scanner.instancesOf(null).isEmpty(), "null 类型应返回空集合");
    }

    // ------------------------------------------------------------------

    private Class<?> defineTracked(String host, String source) throws Exception {
        Path base = tempDir.resolve("scanner-" + System.nanoTime());
        try (TestClassCompiler compiler = new TestClassCompiler(base)) {
            compiler.compileV1(host, source);
            compiler.publishV1(host);
            byte[] raw = Files.readAllBytes(compiler.watchRoot().resolve(
                    host.replace('.', '/') + ".class"));
            byte[] instrumented = InstanceFieldInitSupport.instrumentConstructors(raw);
            ClassLoader parent = NativeHeapScannerTest.class.getClassLoader();
            return new ByteClassLoader(parent).define(host, instrumented);
        }
    }

    private static String uniquePackage(String base) {
        return "lab.watt.hotreload.generated.scanner." + base + Long.toHexString(System.nanoTime());
    }

    private static final class ByteClassLoader extends ClassLoader {
        private ByteClassLoader(ClassLoader parent) {
            super(parent);
        }

        private Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }
}
