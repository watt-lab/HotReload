package lab.watt.hotreload.core.control;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import lab.watt.hotreload.core.HotReloadLog;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 简单版 LiveReload 服务：仅绑定 127.0.0.1，提供静态脚本与 SSE 事件流，资源/模板热更新后通知已打开的页面刷新。
 *
 * <ul>
 *   <li>{@code GET /livereload.js}：返回几行 JS（建立 EventSource 并在收到 reload 事件时刷新页面），带 no-cache</li>
 *   <li>{@code GET /livereload/events}：SSE（{@code text/event-stream}），保持连接并定期发送注释心跳；
 *       {@link #notifyReload()} 向所有连接写入 {@code data: reload}</li>
 * </ul>
 *
 * <p>HTML 页面需引入：{@code <script src="http://127.0.0.1:<port>/livereload.js"></script>}。
 * 服务内部异常被隔离，不会抛到 agent 主流程。</p>
 */
public final class LiveReloadServer implements AutoCloseable {

    /** 默认心跳间隔（毫秒），超过该间隔无事件时写入一行 SSE 注释心跳。 */
    private static final long DEFAULT_HEARTBEAT_INTERVAL_MILLIS = 15_000L;
    private static final long WAIT_SLICE_MILLIS = 100L;
    private static final String SCRIPT_BODY =
            "new EventSource('/livereload/events').onmessage = function () { location.reload(); };\n";
    private static final String SCRIPT_CONTENT_TYPE = "text/javascript; charset=utf-8";
    private static final String EVENT_CONTENT_TYPE = "text/event-stream; charset=utf-8";

    private final HttpServer server;
    private final ExecutorService executor;
    private final Set<SseConnection> connections = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final long heartbeatIntervalMillis;

    /**
     * 创建并绑定本地 LiveReload 服务（尚未开始接受请求，需调用 {@link #start()}）。
     *
     * @param port 监听端口；传 0 由系统分配临时端口，可通过 {@link #port()} 获取实际端口
     */
    public LiveReloadServer(int port) throws IOException {
        this(port, DEFAULT_HEARTBEAT_INTERVAL_MILLIS);
    }

    /**
     * 指定心跳间隔创建服务（包内可见，供测试使用较短间隔）。
     */
    LiveReloadServer(int port, long heartbeatIntervalMillis) throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        this.executor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "hotreload-livereload");
            thread.setDaemon(true);
            return thread;
        });
        this.heartbeatIntervalMillis = Math.max(10L, heartbeatIntervalMillis);
    }

    /**
     * 实际绑定的本地端口（构造时传入 0 时返回系统分配的端口）。
     */
    public int port() {
        return server.getAddress().getPort();
    }

    /**
     * 当前保持连接的 SSE 客户端数量。
     */
    public int clientCount() {
        return connections.size();
    }

    /**
     * 开始接受 HTTP 请求；重复调用无效果。
     */
    public void start() {
        if (closed.get() || !started.compareAndSet(false, true)) {
            return;
        }
        server.createContext("/livereload.js", this::handleScript);
        server.createContext("/livereload/events", this::handleEvents);
        server.createContext("/", this::handleNotFound);
        server.setExecutor(executor);
        server.start();
    }

    /**
     * 通知所有已连接的浏览器页面刷新；无客户端或单连接写入失败时安全忽略。
     */
    public void notifyReload() {
        if (closed.get()) {
            return;
        }
        for (SseConnection connection : connections) {
            if (!connection.send("data: reload\n\n")) {
                connections.remove(connection);
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            server.stop(0);
        } catch (RuntimeException e) {
            HotReloadLog.debug("live reload server stop failed: " + e);
        }
        for (SseConnection connection : connections) {
            connection.closeQuietly();
        }
        connections.clear();
        executor.shutdownNow();
    }

    private void handleScript(HttpExchange exchange) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                respondMethodNotAllowed(exchange, "GET");
                return;
            }
            respondText(exchange, 200, SCRIPT_CONTENT_TYPE, SCRIPT_BODY);
        } catch (Throwable t) {
            HotReloadLog.debug("live reload script request failed: " + t);
        } finally {
            exchange.close();
        }
    }

    private void handleEvents(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            try {
                respondMethodNotAllowed(exchange, "GET");
            } finally {
                exchange.close();
            }
            return;
        }
        if (closed.get()) {
            exchange.close();
            return;
        }
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", EVENT_CONTENT_TYPE);
        headers.set("Cache-Control", "no-cache");
        headers.set("Connection", "keep-alive");
        headers.set("X-Accel-Buffering", "no");
        try {
            exchange.sendResponseHeaders(200, 0);
        } catch (IOException | RuntimeException e) {
            exchange.close();
            return;
        }
        SseConnection connection = new SseConnection(exchange, exchange.getResponseBody());
        connections.add(connection);
        try {
            connection.send(": connected\n\n");
            long lastHeartbeat = System.currentTimeMillis();
            while (!closed.get() && connection.isActive()) {
                try {
                    Thread.sleep(WAIT_SLICE_MILLIS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                long now = System.currentTimeMillis();
                if (now - lastHeartbeat >= heartbeatIntervalMillis) {
                    lastHeartbeat = now;
                    if (!connection.send(": ping\n\n")) {
                        break;
                    }
                }
            }
        } finally {
            connections.remove(connection);
            connection.closeQuietly();
        }
    }

    private void handleNotFound(HttpExchange exchange) throws IOException {
        try {
            respondText(exchange, 404, "text/plain; charset=utf-8", "not found\n");
        } catch (Throwable t) {
            HotReloadLog.debug("live reload request failed: " + t);
        } finally {
            exchange.close();
        }
    }

    private static void respondMethodNotAllowed(HttpExchange exchange, String allow) throws IOException {
        Headers headers = exchange.getResponseHeaders();
        headers.set("Allow", allow);
        respondText(exchange, 405, "text/plain; charset=utf-8", "method not allowed, use " + allow + "\n");
    }

    private static void respondText(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", contentType);
        headers.set("Cache-Control", "no-cache, no-store, must-revalidate");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
            out.flush();
        }
    }

    /**
     * 单个 SSE 连接：写操作集中在同一把锁内，避免 notify 与心跳并发写同一输出流。
     */
    private static final class SseConnection {

        private final HttpExchange exchange;
        private final OutputStream out;
        private final Object writeLock = new Object();
        private volatile boolean active = true;

        SseConnection(HttpExchange exchange, OutputStream out) {
            this.exchange = exchange;
            this.out = out;
        }

        boolean isActive() {
            return active;
        }

        boolean send(String payload) {
            if (!active) {
                return false;
            }
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            synchronized (writeLock) {
                if (!active) {
                    return false;
                }
                try {
                    out.write(bytes);
                    out.flush();
                    return true;
                } catch (IOException | RuntimeException e) {
                    active = false;
                    return false;
                }
            }
        }

        void closeQuietly() {
            active = false;
            synchronized (writeLock) {
                try {
                    out.close();
                } catch (IOException | RuntimeException ignored) {
                    // 连接可能已被客户端关闭
                }
            }
            try {
                exchange.close();
            } catch (RuntimeException ignored) {
                // 忽略重复关闭
            }
        }
    }
}
