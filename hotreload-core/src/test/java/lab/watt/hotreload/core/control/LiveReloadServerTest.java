package lab.watt.hotreload.core.control;

import lab.watt.hotreload.core.HotReloadConfig;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LiveReloadServer 测试：脚本端点、SSE 连接与 notify 推送、心跳、405/404、无客户端安全与关闭释放端口。
 */
class LiveReloadServerTest {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    @Test
    void scriptEndpointReturnsEventSourceJsWithNoCache() throws Exception {
        try (LiveReloadServer server = new LiveReloadServer(0)) {
            server.start();
            HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.port() + "/livereload.js"))
                    .timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, response.statusCode());
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            assertTrue(contentType.startsWith("text/javascript"), contentType);
            String cacheControl = response.headers().firstValue("Cache-Control").orElse("");
            assertTrue(cacheControl.contains("no-cache"), cacheControl);
            assertTrue(response.body().contains("EventSource"), response.body());
            assertTrue(response.body().contains("/livereload/events"), response.body());
            assertTrue(response.body().contains("location.reload()"), response.body());
        }
    }

    @Test
    void wrongMethodReturns405AndUnknownPathReturns404() throws Exception {
        try (LiveReloadServer server = new LiveReloadServer(0)) {
            server.start();
            int port = server.port();
            HttpResponse<String> postScript = CLIENT.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/livereload.js"))
                    .timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(405, postScript.statusCode());
            assertEquals("GET", postScript.headers().firstValue("Allow").orElse(""));

            HttpResponse<String> postEvents = CLIENT.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/livereload/events"))
                    .timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(405, postEvents.statusCode());

            HttpResponse<String> unknown = CLIENT.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/nope"))
                    .timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(404, unknown.statusCode());
        }
    }

    @Test
    void sseClientReceivesReloadEventAfterNotify() throws Exception {
        ExecutorService readerPool = Executors.newSingleThreadExecutor();
        try (LiveReloadServer server = new LiveReloadServer(0)) {
            server.start();
            int port = server.port();
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/livereload/events"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "text/event-stream")
                    .GET().build();
            HttpResponse<InputStream> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, response.statusCode());
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            assertTrue(contentType.startsWith("text/event-stream"), contentType);
            assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-cache"));

            Future<String> dataLine = readerPool.submit(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith("data:")) {
                            return line;
                        }
                    }
                    return null;
                }
            });
            waitUntil(() -> server.clientCount() == 1, 3000L);
            server.notifyReload();
            String received = dataLine.get(5, TimeUnit.SECONDS);
            assertEquals("data: reload", received);
        } finally {
            readerPool.shutdownNow();
        }
    }

    @Test
    void sseConnectionReceivesHeartbeatComment() throws Exception {
        ExecutorService readerPool = Executors.newSingleThreadExecutor();
        try (LiveReloadServer server = new LiveReloadServer(0, 100L)) {
            server.start();
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.port() + "/livereload/events"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "text/event-stream")
                    .GET().build();
            HttpResponse<InputStream> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, response.statusCode());
            Future<String> pingLine = readerPool.submit(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith(": ping")) {
                            return line;
                        }
                    }
                    return null;
                }
            });
            assertEquals(": ping", pingLine.get(5, TimeUnit.SECONDS));
        } finally {
            readerPool.shutdownNow();
        }
    }

    @Test
    void configLiveReloadPortDefaultsToZeroAndReadsSystemProperty() {
        System.clearProperty("hotreload.live-reload-port");
        assertEquals(0, HotReloadConfig.load().liveReloadPort());
        System.setProperty("hotreload.live-reload-port", "17866");
        try {
            assertEquals(17866, HotReloadConfig.load().liveReloadPort());
            System.setProperty("hotreload.live-reload-port", "not-a-port");
            assertEquals(0, HotReloadConfig.load().liveReloadPort());
        } finally {
            System.clearProperty("hotreload.live-reload-port");
        }
    }

    @Test
    void notifyWithoutClientsIsSafeAndCloseReleasesPort() throws Exception {
        LiveReloadServer server = new LiveReloadServer(0);
        server.start();
        int port = server.port();
        server.notifyReload();
        server.notifyReload();
        assertEquals(0, server.clientCount());
        server.close();
        server.close(); // 幂等

        try (LiveReloadServer rebound = new LiveReloadServer(port)) {
            rebound.start();
            assertEquals(port, rebound.port());
            HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/livereload.js"))
                    .timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(200, response.statusCode());
            assertNotNull(response.body());
        }
    }

    private static void waitUntil(Condition condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.test()) {
                return;
            }
            Thread.sleep(20L);
        }
        assertTrue(condition.test(), "condition not met within " + timeoutMillis + "ms");
    }

    @FunctionalInterface
    private interface Condition {
        boolean test();
    }
}
