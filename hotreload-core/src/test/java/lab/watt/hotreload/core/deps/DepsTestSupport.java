package lab.watt.hotreload.core.deps;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * deps 相关测试的公共辅助：写最小合法 zip（jar）、与实现一致的路径规范化、轮询等待。
 */
final class DepsTestSupport {

    private static final long POLL_MILLIS = 20L;

    private DepsTestSupport() {
    }

    /**
     * 写入一个最小合法 jar（含 MANIFEST.MF 与 marker.txt），内容可区分。
     */
    static Path writeJar(Path jar, String marker) throws IOException {
        Path parent = jar.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            out.write(("Manifest-Version: 1.0\r\nX-Marker: " + marker + "\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new ZipEntry("marker.txt"));
            out.write(marker.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar;
    }

    /**
     * 与 {@link DependencyJarAppender} 一致的路径规范化：绝对路径 + 存在时解析符号链接。
     */
    static Path normalized(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        try {
            return absolute.toRealPath();
        } catch (IOException e) {
            return absolute;
        }
    }

    /**
     * 轮询等待条件成立，超时则抛出 AssertionError。
     */
    static void waitUntil(BooleanSupplier condition, long timeoutMillis, String message) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(POLL_MILLIS);
        }
        if (!condition.getAsBoolean()) {
            throw new AssertionError(message);
        }
    }
}
