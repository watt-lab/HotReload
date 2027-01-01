package lab.watt.hotreload.core.control;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import lab.watt.hotreload.core.HotReloadLog;
import lab.watt.hotreload.core.HotReloadVersion;
import lab.watt.hotreload.core.ReloadCoordinator;
import lab.watt.hotreload.core.ReloadTimings;
import lab.watt.hotreload.core.debug.DebugToolkit;
import lab.watt.hotreload.core.debug.SqlMonitor;
import lab.watt.hotreload.core.redefine.ClassRedefinitionEngine;
import lab.watt.hotreload.core.redefine.initfix.InitFixEngine;
import lab.watt.hotreload.core.redefine.initfix.InitFixLedger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * 本地 HTTP 控制接口：仅绑定 127.0.0.1，供外部工具（AI 编码代理 / CLI / MCP）查询运行中 agent 的状态、
 * 触发 rescan、远程写入类/资源热部署、反射调用方法、执行 Groovy 脚本与查询 SQL 监控。所有响应均为
 * {@code application/json; charset=utf-8}，服务内部异常被隔离，不会抛到 agent 主流程。
 *
 * <ul>
 *   <li>{@code GET /status}：版本、pid、重定义模式、监听根目录、最近一次重载概要（含逐类 outcomes）</li>
 *   <li>{@code GET /last-failure}：最近一次失败信息（失败的类/资源、原因、建议 hint 与逐类 outcomes）</li>
 *   <li>{@code POST /trigger}：触发全量 rescan；其它方法返回 405</li>
 *   <li>{@code POST /await}：等待重载完成（generation + timeoutMs），返回是否完成与概要</li>
 *   <li>{@code POST /reload}：远程热部署（base64 类字节/资源内容写入首个 watch root 并触发 rescan）</li>
 *   <li>{@code POST /invoke}：反射调用静态方法、无参构造实例方法或 Spring bean 方法</li>
 *   <li>{@code POST /groovy}：通过 GroovyShell 执行脚本（Groovy 不在 classpath 时 501）</li>
 *   <li>{@code GET /sql}、{@code POST /sql/clear}：最近 SQL 执行记录查询与清空</li>
 *   <li>未知路径返回 404 JSON</li>
 * </ul>
 *
 * <p>配置 {@code hotreload.control-token} 后，POST /reload、/invoke、/groovy、/sql/clear 需携带请求头
 * {@code X-HotReload-Token}，否则返回 401 JSON。</p>
 *
 * <p>最近一次重载/失败信息来自 {@code StatusReporter} 写出的状态文件（若已配置 hotreload.status-file）；
 * 未配置或文件不可读时相关字段返回 {@code available=false} 与空数组。</p>
 */
public final class AgentControlServer implements AutoCloseable {

    /** JSON 响应内容类型。 */
    public static final String CONTENT_TYPE = "application/json; charset=utf-8";

    /** 写操作请求令牌请求头。 */
    public static final String TOKEN_HEADER = "X-HotReload-Token";

    private static final int MAX_FILE_BYTES = 20 * 1024 * 1024;
    private static final int MAX_REQUEST_BODY = 64 * 1024 * 1024;
    private static final Pattern CLASS_NAME_PATTERN =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");
    private static final String SPRING_CONTEXT_REGISTRY =
            "lab.watt.hotreload.plugin.spring.SpringContextRegistry";

    private final HttpServer server;
    private final ExecutorService executor;
    private final String version;
    private final String mode;
    /** JBR 预检运行模式：structure / method-body。 */
    private final String runMode;
    /** JBR 预检提示列表（已格式化为 level/code: message）。 */
    private final List<String> warnings;
    private final List<String> watchRoots;
    private final List<Path> watchRootPaths;
    private final Path statusFile;
    private final Runnable triggerAction;
    private final String controlToken;
    private final AtomicLong triggerCount = new AtomicLong();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ReloadCoordinator coordinator;
    private volatile Long lastTriggeredAt;

    /**
     * 创建并绑定本地控制服务（尚未开始接受请求，需调用 {@link #start()}）。
     *
     * @param port          监听端口；传 0 由系统分配临时端口，可通过 {@link #port()} 获取实际端口
     * @param version       agent 版本号
     * @param mode          重定义模式：enhanced / standard
     * @param watchRoots    监听根目录列表
     * @param statusFile    StatusReporter 状态文件；为空表示无状态文件可读
     * @param triggerAction POST /trigger、POST /reload 的回调（通常委托给 DirectoryWatcher::rescanNow）；为空时返回 503
     */
    public AgentControlServer(int port, String version, String mode, List<Path> watchRoots,
                              Path statusFile, Runnable triggerAction) throws IOException {
        this(port, version, mode, watchRoots, statusFile, triggerAction, null);
    }

    /**
     * 带控制令牌的重载构造器：{@code controlToken} 非空时写操作 POST 接口需携带 {@code X-HotReload-Token}。
     */
    public AgentControlServer(int port, String version, String mode, List<Path> watchRoots,
                              Path statusFile, Runnable triggerAction, String controlToken) throws IOException {
        this(port, version, mode, watchRoots, statusFile, triggerAction, controlToken, null);
    }

    /**
     * 带 reload 协调器的重载构造器：{@code coordinator} 非空时支持 {@code POST /await} 等待重载完成；
     * 为空时 /await 返回 503。
     */
    public AgentControlServer(int port, String version, String mode, List<Path> watchRoots,
                              Path statusFile, Runnable triggerAction, String controlToken,
                              ReloadCoordinator coordinator) throws IOException {
        this(port, version, mode, watchRoots, statusFile, triggerAction, controlToken, coordinator,
                "method-body", List.of());
    }

    /**
     * 带 JBR 预检运行模式与提示的重载构造器：{@code runMode} 为 structure / method-body，
     * {@code warnings} 为预检提示列表，经 {@code GET /status} 的 {@code runMode} / {@code warnings} 字段暴露。
     */
    public AgentControlServer(int port, String version, String mode, List<Path> watchRoots,
                              Path statusFile, Runnable triggerAction, String controlToken,
                              ReloadCoordinator coordinator, String runMode, List<String> warnings)
            throws IOException {
        this.version = version == null || version.isBlank() ? HotReloadVersion.current() : version;
        this.mode = mode == null || mode.isBlank() ? "standard" : mode;
        this.runMode = (runMode == null || runMode.isBlank()) ? "method-body" : runMode;
        this.warnings = warnings == null ? List.of() : List.copyOf(warnings);
        List<String> roots = new ArrayList<>();
        List<Path> rootPaths = new ArrayList<>();
        if (watchRoots != null) {
            for (Path root : watchRoots) {
                if (root != null) {
                    roots.add(root.toString());
                    rootPaths.add(root.toAbsolutePath().normalize());
                }
            }
        }
        this.watchRoots = List.copyOf(roots);
        this.watchRootPaths = List.copyOf(rootPaths);
        this.statusFile = statusFile;
        this.triggerAction = triggerAction;
        this.controlToken = controlToken == null || controlToken.isBlank() ? null : controlToken.trim();
        this.coordinator = coordinator;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        // JDK HttpServer 的 handler 线程不会继承调用方 TCCL，这里显式沿用创建控制服务时的 TCCL，
        // 便于 /invoke 等反射能力按应用类加载器解析类（测试与自定义 ClassLoader 场景也依赖这一点）
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        this.executor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "hotreload-control");
            thread.setDaemon(true);
            if (contextLoader != null) {
                thread.setContextClassLoader(contextLoader);
            }
            return thread;
        });
    }

    /**
     * 实际绑定的本地端口（构造时传入 0 时返回系统分配的端口）。
     */
    public int port() {
        return server.getAddress().getPort();
    }

    /**
     * 开始接受 HTTP 请求；重复调用无效果。
     */
    public void start() {
        if (closed.get() || !started.compareAndSet(false, true)) {
            return;
        }
        server.createContext("/", this::handle);
        server.setExecutor(executor);
        server.start();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            server.stop(0);
        } catch (RuntimeException e) {
            HotReloadLog.debug("control server stop failed: " + e);
        }
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) {
        try {
            route(exchange);
        } catch (Throwable t) {
            HotReloadLog.warn("control request failed for " + exchange.getRequestURI() + ": " + t, t);
            try {
                respond(exchange, 500, errorJson("internal error: " + t.getMessage()), null);
            } catch (Throwable ignored) {
                // 响应已发送或连接已断开，忽略
            } finally {
                exchange.close();
            }
        }
    }

    private void route(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        if ("/status".equals(path)) {
            if (!"GET".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "GET");
                return;
            }
            respond(exchange, 200, statusJson(), null);
            return;
        }
        if ("/last-failure".equals(path)) {
            if (!"GET".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "GET");
                return;
            }
            respond(exchange, 200, lastFailureJson(), null);
            return;
        }
        if ("/trigger".equals(path)) {
            if (!"POST".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "POST");
                return;
            }
            handleTrigger(exchange);
            return;
        }
        if ("/await".equals(path)) {
            if (!"POST".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "POST");
                return;
            }
            handleAwait(exchange);
            return;
        }
        if ("/reload".equals(path)) {
            if (!"POST".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "POST");
                return;
            }
            if (requireToken(exchange)) {
                handleReload(exchange);
            }
            return;
        }
        if ("/invoke".equals(path)) {
            if (!"POST".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "POST");
                return;
            }
            if (requireToken(exchange)) {
                handleInvoke(exchange);
            }
            return;
        }
        if ("/groovy".equals(path)) {
            if (!"POST".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "POST");
                return;
            }
            if (requireToken(exchange)) {
                handleGroovy(exchange);
            }
            return;
        }
        if ("/sql".equals(path)) {
            if (!"GET".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "GET");
                return;
            }
            handleSql(exchange);
            return;
        }
        if ("/sql/clear".equals(path)) {
            if (!"POST".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "POST");
                return;
            }
            if (requireToken(exchange)) {
                handleSqlClear(exchange);
            }
            return;
        }
        if ("/stale".equals(path)) {
            if (!"GET".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "GET");
                return;
            }
            handleStale(exchange);
            return;
        }
        if ("/diagnose".equals(path)) {
            if (!"GET".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "GET");
                return;
            }
            handleDiagnose(exchange);
            return;
        }
        if ("/inspect".equals(path)) {
            if (!"GET".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "GET");
                return;
            }
            handleInspect(exchange);
            return;
        }
        if ("/list-methods".equals(path)) {
            if (!"GET".equalsIgnoreCase(method)) {
                respondMethodNotAllowed(exchange, "GET");
                return;
            }
            handleListMethods(exchange);
            return;
        }
        respond(exchange, 404, errorJson("not found: " + path), null);
    }

    private boolean requireToken(HttpExchange exchange) throws IOException {
        if (controlToken == null) {
            return true;
        }
        String provided = exchange.getRequestHeaders().getFirst(TOKEN_HEADER);
        if (controlToken.equals(provided)) {
            return true;
        }
        respondError(exchange, 401, "unauthorized: missing or invalid " + TOKEN_HEADER);
        return false;
    }

    private void handleTrigger(HttpExchange exchange) throws IOException {
        if (triggerAction == null) {
            respond(exchange, 503, triggerErrorJson("directory watcher is not running"), null);
            return;
        }
        try {
            triggerAction.run();
        } catch (Throwable t) {
            HotReloadLog.warn("control trigger failed: " + t, t);
            respond(exchange, 500, triggerErrorJson("trigger failed: " + t), null);
            return;
        }
        long count = triggerCount.incrementAndGet();
        long now = System.currentTimeMillis();
        lastTriggeredAt = now;
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("triggered", true);
        json.put("triggerCount", count);
        json.put("time", now);
        respond(exchange, 200, toJson(json), null);
    }

    // ------------------------------------------------------------------ POST /await

    private void handleAwait(HttpExchange exchange) throws IOException {
        if (coordinator == null) {
            respondError(exchange, 503, "reload coordinator is not available");
            return;
        }
        Map<String, Object> body;
        try {
            body = readJsonObject(exchange);
        } catch (DebugToolkit.DebugException e) {
            respondError(exchange, e.status(), e.getMessage());
            return;
        }
        long generation = parseLongParam(body.get("generation"), 0L);
        long timeoutMs = parseLongParam(body.get("timeoutMs"), 15000L);
        ReloadCoordinator.AwaitResult result;
        try {
            result = coordinator.awaitReloadComplete(generation, timeoutMs);
        } catch (RuntimeException e) {
            HotReloadLog.warn("await failed: " + e, e);
            respondError(exchange, 500, "await failed: " + e);
            return;
        }
        ReloadCoordinator.FlushSummary summary = result.summary();
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("completed", result.completed());
        json.put("generation", result.generation());
        json.put("applied", summary.applied());
        json.put("skipped", summary.skipped());
        json.put("rejected", summary.rejected());
        json.put("failed", summary.failed());
        json.put("restartRequested", summary.restartRequested());
        json.put("reason", summary.reason());
        respond(exchange, 200, toJson(json), null);
    }

    private static long parseLongParam(Object raw, long fallback) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                // 落到回退值
            }
        }
        return fallback;
    }

    // ------------------------------------------------------------------ POST /reload

    private void handleReload(HttpExchange exchange) throws IOException {
        Map<String, Object> body;
        try {
            body = readJsonObject(exchange);
        } catch (DebugToolkit.DebugException e) {
            respondError(exchange, e.status(), e.getMessage());
            return;
        }
        if (watchRootPaths.isEmpty()) {
            respondError(exchange, 503, "no watch root configured");
            return;
        }
        if (triggerAction == null) {
            respondError(exchange, 503, "directory watcher is not running");
            return;
        }
        Path root = watchRootPaths.get(0);

        List<WriteEntry> classEntries;
        List<WriteEntry> resourceEntries;
        try {
            classEntries = parseWriteEntries(body.get("classes"), true, root);
            resourceEntries = parseWriteEntries(body.get("resources"), false, root);
        } catch (DebugToolkit.DebugException e) {
            respondError(exchange, e.status(), e.getMessage());
            return;
        }

        List<String> writtenClasses = new ArrayList<>();
        List<String> writtenResources = new ArrayList<>();
        try {
            for (WriteEntry entry : classEntries) {
                writeFile(entry.target(), entry.bytes());
                writtenClasses.add(entry.name());
            }
            for (WriteEntry entry : resourceEntries) {
                writeFile(entry.target(), entry.bytes());
                writtenResources.add(entry.name());
            }
        } catch (IOException | RuntimeException e) {
            HotReloadLog.warn("control reload write failed: " + e, e);
            respondError(exchange, 500, "failed to write files: " + e);
            return;
        }
        try {
            triggerAction.run();
        } catch (Throwable t) {
            HotReloadLog.warn("control reload trigger failed: " + t, t);
            respondError(exchange, 500, "trigger failed: " + t);
            return;
        }
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("ok", true);
        json.put("classes", writtenClasses);
        json.put("resources", writtenResources);
        json.put("triggered", true);
        respond(exchange, 200, toJson(json), null);
    }

    private record WriteEntry(String name, Path target, byte[] bytes) {
    }

    private static List<WriteEntry> parseWriteEntries(Object raw, boolean classEntry, Path root)
            throws DebugToolkit.DebugException {
        String field = classEntry ? "classes" : "resources";
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw new DebugToolkit.DebugException(400, field + " must be an array");
        }
        List<WriteEntry> entries = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new DebugToolkit.DebugException(400, field + " entries must be objects");
            }
            String rawName = classEntry ? requireString(map.get("name"), "name") : requireString(map.get("path"), "path");
            String encoded = requireString(map.get("bytes"), "bytes");
            if (classEntry) {
                String className = validateClassName(rawName);
                Path target = root.resolve(className.replace('.', '/') + ".class").normalize();
                if (!target.startsWith(root)) {
                    throw new DebugToolkit.DebugException(400, "invalid class name: " + rawName);
                }
                byte[] bytes = decodeBase64(encoded, "class " + className);
                entries.add(new WriteEntry(className, target, bytes));
            } else {
                String resourcePath = validateResourcePath(rawName, root);
                Path target = root.resolve(resourcePath).normalize();
                if (!target.startsWith(root)) {
                    throw new DebugToolkit.DebugException(400, "invalid resource path: " + rawName);
                }
                byte[] bytes = decodeBase64(encoded, "resource " + resourcePath);
                entries.add(new WriteEntry(resourcePath, target, bytes));
            }
        }
        return entries;
    }

    private static String validateClassName(String raw) throws DebugToolkit.DebugException {
        if (raw == null || raw.isBlank()) {
            throw new DebugToolkit.DebugException(400, "class name is required");
        }
        String name = raw.trim();
        if (!CLASS_NAME_PATTERN.matcher(name).matches()) {
            throw new DebugToolkit.DebugException(400, "invalid class name: " + raw);
        }
        return name;
    }

    private static String validateResourcePath(String raw, Path root) throws DebugToolkit.DebugException {
        if (raw == null || raw.isBlank()) {
            throw new DebugToolkit.DebugException(400, "resource path is required");
        }
        String path = raw.replace('\\', '/');
        if (path.startsWith("/") || path.matches("^[A-Za-z]:.*") || path.indexOf('\0') >= 0) {
            throw new DebugToolkit.DebugException(400, "invalid resource path (absolute or illegal): " + raw);
        }
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new DebugToolkit.DebugException(400, "invalid resource path: " + raw);
            }
        }
        Path resolved = root.resolve(path).normalize();
        if (!resolved.startsWith(root)) {
            throw new DebugToolkit.DebugException(400, "invalid resource path (escapes watch root): " + raw);
        }
        return path;
    }

    private static byte[] decodeBase64(String encoded, String label) throws DebugToolkit.DebugException {
        String compact = encoded.replaceAll("\\s+", "");
        long maxEncoded = ((long) MAX_FILE_BYTES + 2) / 3 * 4 + 4;
        if (compact.length() > maxEncoded) {
            throw new DebugToolkit.DebugException(400, label + " exceeds " + (MAX_FILE_BYTES / (1024 * 1024)) + "MB limit");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(compact);
        } catch (IllegalArgumentException e) {
            throw new DebugToolkit.DebugException(400, "invalid base64 for " + label + ": " + e.getMessage());
        }
        if (decoded.length > MAX_FILE_BYTES) {
            throw new DebugToolkit.DebugException(400, label + " exceeds " + (MAX_FILE_BYTES / (1024 * 1024)) + "MB limit");
        }
        return decoded;
    }

    private static void writeFile(Path target, byte[] bytes) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(target, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
    }

    // ------------------------------------------------------------------ POST /invoke

    private void handleInvoke(HttpExchange exchange) throws IOException {
        Map<String, Object> body;
        try {
            body = readJsonObject(exchange);
            String className = optionalString(body.get("className"), "className");
            String bean = optionalString(body.get("bean"), "bean");
            String method = optionalString(body.get("method"), "method");
            List<String> args = parseArgs(body.get("args"));
            DebugToolkit.InvokeResult result;
            if ((className == null || className.isBlank()) && bean != null && !bean.isBlank()) {
                // bean 可传 bean 名，也可传类型全名/简单名：先按 bean 名查找，找不到再按类型匹配
                result = invokeBeanOrType(bean.trim(), method, args);
            } else {
                result = DebugToolkit.invoke(className, bean, method, args);
            }
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("ok", true);
            json.put("result", result.result());
            json.put("resultType", result.resultType());
            json.put("elapsedMs", result.elapsedMs());
            respond(exchange, 200, toJson(json), null);
        } catch (DebugToolkit.DebugException e) {
            respondError(exchange, e.status(), e.getMessage());
        }
    }

    /**
     * 先按 bean 名反射调用；仅在「找不到该 bean 名」时回退到按类型（全名/简单名）解析出 bean 名后重试。
     */
    private static DebugToolkit.InvokeResult invokeBeanOrType(String bean, String method, List<String> args)
            throws DebugToolkit.DebugException {
        try {
            return DebugToolkit.invoke(null, bean, method, args);
        } catch (DebugToolkit.DebugException notFound) {
            if (notFound.status() != 404 || !String.valueOf(notFound.getMessage()).startsWith("no bean named")) {
                throw notFound;
            }
            String resolved = resolveBeanNameByType(bean);
            if (resolved == null) {
                throw notFound;
            }
            return DebugToolkit.invoke(null, resolved, method, args);
        }
    }

    /**
     * 在活跃 Spring 上下文中按 bean 名解析实例的 Class：先 getBean(name) 取实例再 getClass()，
     * 找不到时返回 null（调用方可回退到按类型解析）。
     */
    private static Class<?> resolveBeanClassByName(String beanName) {
        if (beanName == null || beanName.isBlank()) {
            return null;
        }
        Class<?> registry;
        try {
            registry = loadClassByName(SPRING_CONTEXT_REGISTRY);
        } catch (ClassNotFoundException | LinkageError | RuntimeException e) {
            return null;
        }
        List<Object> contexts = new ArrayList<>();
        try {
            Method getActiveContexts = registry.getMethod("getActiveContexts");
            Object value = getActiveContexts.invoke(null);
            if (value instanceof List<?> list) {
                for (Object item : list) {
                    if (item != null) {
                        contexts.add(item);
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
        for (Object context : contexts) {
            Method getBean = findSingleParamMethod(context.getClass(), "getBean", String.class);
            if (getBean == null) {
                continue;
            }
            try {
                makeAccessible(getBean);
                Object beanInstance = getBean.invoke(context, beanName.trim());
                if (beanInstance != null) {
                    return beanInstance.getClass();
                }
            } catch (Throwable ignored) {
                // 当前上下文没有该 bean，尝试下一个
            }
        }
        return null;
    }

    /**
     * 在活跃 Spring 上下文中按类型解析 bean 名：优先 getBeansOfType(Class)（全名可加载时），
     * 再退回扫描 bean 定义名并比较类型名（支持简单类名）。
     */
    private static String resolveBeanNameByType(String typeName) {
        if (typeName == null || typeName.isBlank()) {
            return null;
        }
        Class<?> registry;
        try {
            registry = loadClassByName(SPRING_CONTEXT_REGISTRY);
        } catch (ClassNotFoundException | LinkageError | RuntimeException e) {
            return null;
        }
        List<Object> contexts = new ArrayList<>();
        try {
            Method getActiveContexts = registry.getMethod("getActiveContexts");
            Object value = getActiveContexts.invoke(null);
            if (value instanceof List<?> list) {
                for (Object item : list) {
                    if (item != null) {
                        contexts.add(item);
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            HotReloadLog.debug("cannot query active Spring contexts for type invoke: " + e);
            return null;
        }
        if (contexts.isEmpty()) {
            return null;
        }
        String trimmed = typeName.trim();
        Class<?> targetType = tryLoadClass(trimmed);
        for (Object context : contexts) {
            String resolved = null;
            if (targetType != null) {
                resolved = findBeanNameByType(context, targetType);
            }
            if (resolved == null) {
                resolved = findBeanNameByTypeName(context, trimmed);
            }
            if (resolved != null) {
                return resolved;
            }
        }
        return null;
    }

    private static String findBeanNameByType(Object context, Class<?> targetType) {
        Method getBeansOfType = findSingleParamMethod(context.getClass(), "getBeansOfType", Class.class);
        if (getBeansOfType != null) {
            try {
                makeAccessible(getBeansOfType);
                String name = pickBeanName(getBeansOfType.invoke(context, targetType), targetType);
                if (name != null) {
                    return name;
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                HotReloadLog.debug("Spring getBeansOfType failed: " + e);
            }
        }
        Method getBeanNamesForType = findSingleParamMethod(context.getClass(), "getBeanNamesForType", Class.class);
        if (getBeanNamesForType != null) {
            try {
                makeAccessible(getBeanNamesForType);
                return pickBeanName(getBeanNamesForType.invoke(context, targetType), targetType);
            } catch (ReflectiveOperationException | RuntimeException e) {
                HotReloadLog.debug("Spring getBeanNamesForType failed: " + e);
            }
        }
        return null;
    }

    private static String findBeanNameByTypeName(Object context, String typeName) {
        Method getBeanDefinitionNames = findNoArgMethod(context.getClass(), "getBeanDefinitionNames");
        if (getBeanDefinitionNames == null) {
            return null;
        }
        Object namesRaw;
        try {
            makeAccessible(getBeanDefinitionNames);
            namesRaw = getBeanDefinitionNames.invoke(context);
        } catch (ReflectiveOperationException | RuntimeException e) {
            HotReloadLog.debug("Spring getBeanDefinitionNames failed: " + e);
            return null;
        }
        if (!(namesRaw instanceof String[] names)) {
            return null;
        }
        Method getType = findSingleParamMethod(context.getClass(), "getType", String.class);
        Method getBean = findSingleParamMethod(context.getClass(), "getBean", String.class);
        for (String beanName : names) {
            if (beanName == null || beanName.isBlank()) {
                continue;
            }
            Class<?> beanType = null;
            if (getType != null) {
                try {
                    makeAccessible(getType);
                    Object value = getType.invoke(context, beanName);
                    if (value instanceof Class<?> cls) {
                        beanType = cls;
                    }
                } catch (ReflectiveOperationException | RuntimeException e) {
                    HotReloadLog.debug("Spring getType failed for " + beanName + ": " + e);
                }
            }
            if (beanType == null && getBean != null) {
                try {
                    makeAccessible(getBean);
                    Object bean = getBean.invoke(context, beanName);
                    if (bean != null) {
                        beanType = bean.getClass();
                    }
                } catch (ReflectiveOperationException | RuntimeException e) {
                    HotReloadLog.debug("Spring getBean failed for " + beanName + ": " + e);
                }
            }
            if (beanType != null && matchesTypeName(beanType, typeName)) {
                return beanName;
            }
        }
        return null;
    }

    private static String pickBeanName(Object candidates, Class<?> targetType) {
        String preferred = decapitalize(targetType.getSimpleName());
        if (candidates instanceof Map<?, ?> map && !map.isEmpty()) {
            if (map.containsKey(preferred)) {
                return preferred;
            }
            return String.valueOf(map.keySet().iterator().next());
        }
        if (candidates instanceof Collection<?> collection && !collection.isEmpty()) {
            for (Object candidate : collection) {
                String name = String.valueOf(candidate);
                if (preferred.equals(name)) {
                    return name;
                }
            }
            return String.valueOf(collection.iterator().next());
        }
        if (candidates instanceof String[] names && names.length > 0) {
            for (String name : names) {
                if (preferred.equals(name)) {
                    return name;
                }
            }
            return names[0];
        }
        return null;
    }

    private static boolean matchesTypeName(Class<?> beanType, String typeName) {
        String simpleName = beanType.getSimpleName();
        return beanType.getName().equals(typeName)
                || simpleName.equals(typeName)
                || decapitalize(simpleName).equals(typeName);
    }

    private static String decapitalize(String name) {
        if (name == null || name.isEmpty()) {
            return name;
        }
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private static Method findSingleParamMethod(Class<?> type, String name, Class<?> paramType) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == 1
                        && method.getParameterTypes()[0] == paramType) {
                    return method;
                }
            }
        }
        for (Class<?> iface : collectInterfaces(type)) {
            try {
                Method method = iface.getMethod(name, paramType);
                if (method != null) {
                    return method;
                }
            } catch (NoSuchMethodException ignored) {
                // 继续查找
            }
        }
        return null;
    }

    private static Method findNoArgMethod(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == 0) {
                    return method;
                }
            }
        }
        for (Class<?> iface : collectInterfaces(type)) {
            try {
                Method method = iface.getMethod(name);
                if (method != null) {
                    return method;
                }
            } catch (NoSuchMethodException ignored) {
                // 继续查找
            }
        }
        return null;
    }

    private static List<Class<?>> collectInterfaces(Class<?> type) {
        Set<Class<?>> collected = new LinkedHashSet<>();
        collectInterfaces(type, collected);
        return new ArrayList<>(collected);
    }

    private static void collectInterfaces(Class<?> type, Set<Class<?>> collected) {
        if (type == null) {
            return;
        }
        for (Class<?> iface : type.getInterfaces()) {
            if (collected.add(iface)) {
                collectInterfaces(iface, collected);
            }
        }
        collectInterfaces(type.getSuperclass(), collected);
    }

    private static void makeAccessible(Method method) {
        try {
            method.setAccessible(true);
        } catch (RuntimeException ignored) {
            // 模块限制等情况下保持原样，invoke 时再报错
        }
    }

    private static Class<?> loadClassByName(String name) throws ClassNotFoundException {
        ClassNotFoundException last = null;
        for (ClassLoader loader : candidateClassLoaders()) {
            try {
                return Class.forName(name, false, loader);
            } catch (ClassNotFoundException e) {
                last = e;
            }
        }
        throw last != null ? last : new ClassNotFoundException(name);
    }

    private static Class<?> tryLoadClass(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return loadClassByName(name);
        } catch (ClassNotFoundException | LinkageError | RuntimeException e) {
            return null;
        }
    }

    private static List<ClassLoader> candidateClassLoaders() {
        Set<ClassLoader> loaders = new LinkedHashSet<>();
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        if (context != null) {
            loaders.add(context);
        }
        ClassLoader own = AgentControlServer.class.getClassLoader();
        if (own != null) {
            loaders.add(own);
        }
        ClassLoader system = ClassLoader.getSystemClassLoader();
        if (system != null) {
            loaders.add(system);
        }
        loaders.add(null); // bootstrap
        return new ArrayList<>(loaders);
    }

    private static List<String> parseArgs(Object raw) throws DebugToolkit.DebugException {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw new DebugToolkit.DebugException(400, "args must be an array");
        }
        List<String> args = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item == null) {
                args.add(null);
            } else if (item instanceof String || item instanceof Number || item instanceof Boolean) {
                args.add(String.valueOf(item));
            } else if (item instanceof List<?> nested) {
                List<String> parts = new ArrayList<>(nested.size());
                for (Object element : nested) {
                    parts.add(element == null ? "null" : String.valueOf(element));
                }
                args.add(String.join(",", parts));
            } else {
                throw new DebugToolkit.DebugException(400,
                        "args elements must be strings, numbers, booleans or arrays");
            }
        }
        return args;
    }

    // ------------------------------------------------------------------ POST /groovy

    private void handleGroovy(HttpExchange exchange) throws IOException {
        Map<String, Object> body;
        try {
            body = readJsonObject(exchange);
            String script = optionalString(body.get("script"), "script");
            String result = DebugToolkit.evaluateGroovy(script);
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("ok", true);
            json.put("result", result);
            respond(exchange, 200, toJson(json), null);
        } catch (DebugToolkit.DebugException e) {
            respondError(exchange, e.status(), e.getMessage());
        }
    }

    // ------------------------------------------------------------------ GET /sql、POST /sql/clear

    private void handleSql(HttpExchange exchange) throws IOException {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("ok", true);
        json.put("capacity", SqlMonitor.capacity());
        List<Map<String, Object>> records = new ArrayList<>();
        for (SqlMonitor.Record record : SqlMonitor.snapshot()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sql", record.sql());
            item.put("elapsedMs", record.elapsedMs());
            item.put("time", record.time());
            records.add(item);
        }
        json.put("records", records);
        respond(exchange, 200, toJson(json), null);
    }

    private void handleSqlClear(HttpExchange exchange) throws IOException {
        SqlMonitor.clear();
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("ok", true);
        respond(exchange, 200, toJson(json), null);
    }

    // ------------------------------------------------------------------ GET /stale、/diagnose、/inspect（只读证据工具）

    private void handleStale(HttpExchange exchange) throws IOException {
        ReloadCoordinator coordinator = this.coordinator;
        Map<String, Object> json = new LinkedHashMap<>();
        if (coordinator == null || coordinator.engine() == null) {
            respondError(exchange, 503, "reload coordinator is not available");
            return;
        }
        try {
            List<ClassRedefinitionEngine.StaleEntry> stale = coordinator.engine().staleClasses();
            List<Map<String, Object>> items = new ArrayList<>(stale.size());
            for (ClassRedefinitionEngine.StaleEntry entry : stale) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("className", entry.className());
                item.put("classLoader", entry.classLoader());
                item.put("reason", entry.reason());
                item.put("digest", entry.digest());
                items.add(item);
            }
            json.put("ok", true);
            json.put("staleCount", items.size());
            json.put("stale", items);
            respond(exchange, 200, toJson(json), null);
        } catch (Throwable t) {
            HotReloadLog.warn("stale check failed: " + t, t);
            respondError(exchange, 500, "stale check failed: " + t);
        }
    }

    private void handleDiagnose(HttpExchange exchange) throws IOException {
        Map<String, Object> json = new LinkedHashMap<>();
        StatusSnapshot snapshot = loadStatus();
        // 最近一轮概要（applied/skipped/rejected/failed、generation、是否快速重启）
        Map<String, Object> lastReload = lastReloadMap(snapshot);
        json.put("lastReload", lastReload);
        // 最近一次失败（failed、hints、outcomes）
        Map<String, Object> lastFailure = new LinkedHashMap<>();
        if (snapshot == null) {
            lastFailure.put("available", false);
            lastFailure.put("hasFailure", false);
            lastFailure.put("failed", List.of());
            lastFailure.put("hints", List.of());
            lastFailure.put("outcomes", List.of());
        } else {
            lastFailure.put("available", true);
            lastFailure.put("hasFailure", snapshot.hasFailure());
            lastFailure.put("status", snapshot.status());
            lastFailure.put("failed", snapshot.failed());
            lastFailure.put("hints", snapshot.hints());
            lastFailure.put("outcomes", outcomeMaps(snapshot.outcomes()));
        }
        json.put("lastFailure", lastFailure);
        // 协调器最近一轮概要（被拒绝 outcome、失败计数与原因）
        if (coordinator != null) {
            ReloadCoordinator.FlushSummary flush = coordinator.lastFlushSummary();
            Map<String, Object> flushMap = new LinkedHashMap<>();
            flushMap.put("generation", flush.generation());
            flushMap.put("applied", flush.applied());
            flushMap.put("skipped", flush.skipped());
            flushMap.put("rejected", flush.rejected());
            flushMap.put("failed", flush.failed());
            flushMap.put("restartRequested", flush.restartRequested());
            flushMap.put("reason", flush.reason());
            json.put("flushSummary", flushMap);
            List<Map<String, Object>> rejectedOutcomes = new ArrayList<>();
            if (snapshot != null) {
                for (StatusOutcome outcome : snapshot.outcomes()) {
                    if ("rejected".equals(outcome.status())) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("className", outcome.className());
                        item.put("reason", outcome.reason());
                        rejectedOutcomes.add(item);
                    }
                }
            }
            json.put("rejectedOutcomes", rejectedOutcomes);
        }
        // InitFix ledger 失败记录
        List<Map<String, Object>> ledger = new ArrayList<>();
        try {
            for (InitFixLedger.LedgerEntry entry : InitFixEngine.ledger().allEntries()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("owner", entry.owner());
                item.put("field", entry.field());
                item.put("reasonCode", entry.reasonCode() == null ? null : entry.reasonCode().name());
                item.put("detail", entry.detail());
                item.put("attempts", entry.attempts());
                item.put("lastAttempt", entry.lastAttempt());
                ledger.add(item);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("cannot read initfix ledger: " + t);
        }
        json.put("initfixLedger", ledger);
        // 异常摘要/堆栈截断：从 failed 列表与 hints 提取可读失败原因
        List<String> failureHints = snapshot == null ? List.of() : snapshot.hints();
        List<String> failureSummary = snapshot == null ? List.of() : snapshot.failed();
        json.put("failureHints", failureHints);
        json.put("failureSummary", failureSummary);
        json.put("restartAdvice", needsRestartAdvice(snapshot, failureHints));
        respond(exchange, 200, toJson(json), null);
    }

    private static boolean needsRestartAdvice(StatusSnapshot snapshot, List<String> hints) {
        if (snapshot != null && snapshot.hasFailure()) {
            for (String hint : hints) {
                if (hint != null && hint.contains("重启")) {
                    return true;
                }
            }
        }
        return false;
    }

    private void handleInspect(HttpExchange exchange) throws IOException {
        ReloadCoordinator coordinator = this.coordinator;
        Map<String, Object> json = new LinkedHashMap<>();
        if (coordinator == null || coordinator.engine() == null) {
            respondError(exchange, 503, "reload coordinator is not available");
            return;
        }
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String className = query.get("className");
        String instanceIndexRaw = query.get("instanceId");
        String fieldName = query.get("field");
        Integer instanceIndex = null;
        if (instanceIndexRaw != null && !instanceIndexRaw.isBlank()) {
            try {
                instanceIndex = Integer.parseInt(instanceIndexRaw.trim());
            } catch (NumberFormatException ignored) {
                // 非法序号：留空，仅返回类信息
            }
        }
        try {
            Map<String, Object> info = coordinator.engine().inspect(className, instanceIndex, fieldName);
            json.put("ok", true);
            json.putAll(info);
            respond(exchange, 200, toJson(json), null);
        } catch (Throwable t) {
            HotReloadLog.warn("inspect failed: " + t, t);
            json.put("ok", false);
            json.put("error", "inspect failed: " + t);
            respond(exchange, 200, toJson(json), null);
        }
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> result = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return result;
        }
        for (String pair : raw.split("&")) {
            int idx = pair.indexOf('=');
            if (idx < 0) {
                result.put(pair, "");
                continue;
            }
            String key = urlDecode(pair.substring(0, idx));
            String value = urlDecode(pair.substring(idx + 1));
            result.put(key, value);
        }
        return result;
    }

    private static String urlDecode(String text) {
        try {
            return java.net.URLDecoder.decode(text, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return text;
        }
    }

    // ------------------------------------------------------------------ GET /list-methods（只读方法发现）

    private void handleListMethods(HttpExchange exchange) throws IOException {
        Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
        String className = query.get("className");
        String bean = query.get("bean");
        Object targetClass;
        String targetLabel;
        if (bean != null && !bean.isBlank()) {
            // 先按 bean 名解析实例，取其 Class；再回退按类型全名/简单名解析
            Class<?> type = tryLoadClass(bean.trim());
            if (type == null) {
                type = resolveBeanClassByName(bean.trim());
            }
            if (type == null) {
                type = tryLoadClass(bean.trim());
            }
            if (type == null) {
                respondError(exchange, 404, "bean or class not found: " + bean);
                return;
            }
            targetClass = type;
            targetLabel = "bean: " + bean;
        } else if (className != null && !className.isBlank()) {
            try {
                targetClass = loadClassByName(className.trim());
            } catch (ClassNotFoundException e) {
                respondError(exchange, 404, "class not found: " + className);
                return;
            }
            targetLabel = "class: " + className;
        } else {
            respondError(exchange, 400, "className or bean query parameter is required");
            return;
        }
        List<Map<String, Object>> methods = new ArrayList<>();
        Class<?> cls = (Class<?>) targetClass;
        Set<String> seen = new LinkedHashSet<>();
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                String key = signatureKey(method);
                if (seen.add(key)) {
                    methods.add(methodMap(method, cls));
                }
            }
        }
        for (Class<?> iface : collectInterfaces(cls)) {
            for (Method method : iface.getMethods()) {
                if (method.isBridge() || method.isSynthetic()) {
                    continue;
                }
                String key = signatureKey(method);
                if (seen.add(key)) {
                    methods.add(methodMap(method, cls));
                }
            }
        }
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("ok", true);
        json.put("target", targetLabel);
        json.put("className", cls.getName());
        json.put("simpleName", cls.getSimpleName());
        json.put("methodCount", methods.size());
        json.put("methods", methods);
        respond(exchange, 200, toJson(json), null);
    }

    private static String signatureKey(Method method) {
        StringBuilder sb = new StringBuilder(method.getName());
        sb.append('(');
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(types[i].getName());
        }
        sb.append(')');
        return sb.toString();
    }

    private static Map<String, Object> methodMap(Method method, Class<?> declaringClass) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", method.getName());
        List<String> paramTypes = new ArrayList<>();
        List<String> paramNames = new ArrayList<>();
        Class<?>[] types = method.getParameterTypes();
        for (Class<?> type : types) {
            paramTypes.add(type.getName());
        }
        map.put("paramTypes", paramTypes);
        map.put("paramCount", types.length);
        map.put("returnType", method.getReturnType().getName());
        int mods = method.getModifiers();
        map.put("static", Modifier.isStatic(mods));
        map.put("public", Modifier.isPublic(mods));
        map.put("abstract", Modifier.isAbstract(mods));
        map.put("declaringClass", method.getDeclaringClass().getName());
        return map;
    }

    // ------------------------------------------------------------------ 请求体解析

    private static Map<String, Object> readJsonObject(HttpExchange exchange)
            throws IOException, DebugToolkit.DebugException {
        byte[] raw = readBody(exchange);
        if (raw.length == 0) {
            throw new DebugToolkit.DebugException(400, "request body is empty");
        }
        Object parsed = DebugToolkit.parseJson(new String(raw, StandardCharsets.UTF_8));
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new DebugToolkit.DebugException(400, "request body must be a JSON object");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            result.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return result;
    }

    private static byte[] readBody(HttpExchange exchange) throws IOException, DebugToolkit.DebugException {
        try (InputStream in = exchange.getRequestBody()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) >= 0) {
                total += read;
                if (total > MAX_REQUEST_BODY) {
                    throw new DebugToolkit.DebugException(400, "request body exceeds limit");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static String requireString(Object value, String field) throws DebugToolkit.DebugException {
        if (!(value instanceof String text)) {
            throw new DebugToolkit.DebugException(400, field + " must be a string");
        }
        return text;
    }

    private static String optionalString(Object value, String field) throws DebugToolkit.DebugException {
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new DebugToolkit.DebugException(400, field + " must be a string");
        }
        return text;
    }

    // ------------------------------------------------------------------ 状态快照（保持原有行为）

    private String statusJson() {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("version", version);
        json.put("pid", ProcessHandle.current().pid());
        json.put("mode", mode);
        json.put("runMode", runMode);
        json.put("warnings", warnings);
        json.put("watchRoots", watchRoots);
        json.put("controlPort", port());
        json.put("triggerCount", triggerCount.get());
        json.put("lastTriggeredAt", lastTriggeredAt);
        StatusSnapshot snapshot = loadStatus();
        json.put("lastReload", lastReloadMap(snapshot));
        json.put("generation", coordinator == null ? 0L : coordinator.lastGeneration());
        String startupTimings = snapshot == null ? null : snapshot.startupTimings();
        if (startupTimings != null) {
            json.put("startupTimings", startupTimings);
        }
        return toJson(json);
    }

    private String lastFailureJson() {
        StatusSnapshot snapshot = loadStatus();
        Map<String, Object> json = new LinkedHashMap<>();
        if (snapshot == null) {
            json.put("available", false);
            json.put("hasFailure", false);
            json.put("status", "unknown");
            json.put("time", null);
            json.put("seq", null);
            json.put("failed", List.of());
            json.put("hints", List.of());
            json.put("resources", List.of());
            json.put("outcomes", List.of());
            return toJson(json);
        }
        json.put("available", true);
        json.put("hasFailure", snapshot.hasFailure());
        json.put("status", snapshot.status());
        json.put("time", snapshot.time());
        json.put("seq", snapshot.seq());
        json.put("failed", snapshot.failed());
        json.put("hints", snapshot.hints());
        json.put("resources", snapshot.resources());
        json.put("outcomes", outcomeMaps(snapshot.outcomes()));
        return toJson(json);
    }

    private static Map<String, Object> lastReloadMap(StatusSnapshot snapshot) {
        Map<String, Object> reload = new LinkedHashMap<>();
        if (snapshot == null) {
            reload.put("available", false);
            reload.put("status", "unknown");
            reload.put("time", null);
            reload.put("seq", null);
            reload.put("redefined", List.of());
            reload.put("resources", List.of());
            reload.put("failed", List.of());
            reload.put("hints", List.of());
            reload.put("outcomes", List.of());
            return reload;
        }
        reload.put("available", true);
        reload.put("status", snapshot.status());
        reload.put("time", snapshot.time());
        reload.put("seq", snapshot.seq());
        reload.put("redefined", snapshot.redefined());
        reload.put("resources", snapshot.resources());
        reload.put("failed", snapshot.failed());
        reload.put("hints", snapshot.hints());
        reload.put("outcomes", outcomeMaps(snapshot.outcomes()));
        ReloadTimings timings = snapshot.timings();
        if (timings != null) {
            reload.put("timings", timingsMap(timings));
        }
        return reload;
    }

    /** lastReload.timings 结构：各阶段毫秒数 + 逐插件明细（名称/毫秒）。 */
    private static Map<String, Object> timingsMap(ReloadTimings timings) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("debounce", timings.debounceMs());
        map.put("collect", timings.collectMs());
        map.put("engine", timings.engineMs());
        map.put("safetyGate", timings.safetyGateMs());
        map.put("phaseA", timings.phaseAMs());
        map.put("phaseB", timings.phaseBMs());
        map.put("phaseC", timings.phaseCMs());
        map.put("pluginRefresh", timings.pluginRefreshMs());
        map.put("total", timings.totalMs());
        List<Map<String, Object>> plugins = new ArrayList<>(timings.pluginTimings().size());
        for (Map.Entry<String, Long> entry : timings.pluginTimings().entrySet()) {
            Map<String, Object> plugin = new LinkedHashMap<>();
            plugin.put("name", entry.getKey());
            plugin.put("ms", entry.getValue());
            plugins.add(plugin);
        }
        map.put("plugins", plugins);
        return map;
    }

    private static List<Map<String, Object>> outcomeMaps(List<StatusOutcome> outcomes) {
        List<Map<String, Object>> list = new ArrayList<>(outcomes.size());
        for (StatusOutcome outcome : outcomes) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("className", outcome.className());
            map.put("status", outcome.status());
            map.put("reason", outcome.reason());
            list.add(map);
        }
        return list;
    }

    /**
     * 读取 StatusReporter 状态文件并解析为快照；未配置、文件不存在或解析失败时返回 null。
     */
    private StatusSnapshot loadStatus() {
        Path file = statusFile;
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException | RuntimeException e) {
            HotReloadLog.debug("cannot read status file " + file + ": " + e);
            return null;
        }
        return new StatusSnapshot(
                properties.getProperty("status", "unknown"),
                parseLong(properties.getProperty("time")),
                parseLong(properties.getProperty("seq")),
                splitList(properties.getProperty("redefined"), ","),
                splitList(properties.getProperty("resources"), ","),
                splitList(properties.getProperty("failed"), "; "),
                splitList(properties.getProperty("hints"), "; "),
                parseOutcomes(properties.getProperty("outcomes")),
                ReloadTimings.load(properties),
                properties.getProperty("startupTimings"));
    }

    private record StatusSnapshot(String status, Long time, Long seq,
                                  List<String> redefined, List<String> resources,
                                  List<String> failed, List<String> hints,
                                  List<StatusOutcome> outcomes,
                                  ReloadTimings timings, String startupTimings) {
        boolean hasFailure() {
            return "failed".equals(status) || !failed.isEmpty();
        }
    }

    private record StatusOutcome(String className, String status, String reason) {
    }

    private static List<StatusOutcome> parseOutcomes(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<StatusOutcome> outcomes = new ArrayList<>();
        for (String part : splitList(raw, "; ")) {
            String[] fields = part.split(Pattern.quote("|"), 3);
            String className = fields.length > 0 ? fields[0].trim() : "";
            String status = fields.length > 1 ? fields[1].trim() : "";
            String reason = fields.length > 2 ? fields[2].trim() : "";
            if (!className.isEmpty() || !status.isEmpty()) {
                outcomes.add(new StatusOutcome(className, status, reason));
            }
        }
        return outcomes;
    }

    private static List<String> splitList(String raw, String delimiter) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (String part : raw.split(Pattern.quote(delimiter))) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                values.add(trimmed);
            }
        }
        return values;
    }

    private static Long parseLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void respondMethodNotAllowed(HttpExchange exchange, String allow) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Allow", allow);
        respond(exchange, 405, errorJson("method not allowed, use " + allow), headers);
    }

    private static void respondError(HttpExchange exchange, int status, String message) throws IOException {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("ok", false);
        json.put("error", message);
        respond(exchange, status, toJson(json), null);
    }

    private static void respond(HttpExchange exchange, int status, String json,
                                Map<String, String> extraHeaders) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        Headers headers = exchange.getResponseHeaders();
        headers.set("Content-Type", CONTENT_TYPE);
        headers.set("Cache-Control", "no-store");
        if (extraHeaders != null) {
            extraHeaders.forEach(headers::set);
        }
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
            out.flush();
        } finally {
            exchange.close();
        }
    }

    private static String errorJson(String message) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("error", message);
        return toJson(json);
    }

    private static String triggerErrorJson(String message) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("triggered", false);
        json.put("error", message);
        return toJson(json);
    }

    private static String toJson(Object value) {
        StringBuilder sb = new StringBuilder(128);
        writeJson(value, sb);
        return sb.toString();
    }

    private static void writeJson(Object value, StringBuilder sb) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String text) {
            writeString(text, sb);
        } else if (value instanceof Boolean || value instanceof Number) {
            sb.append(value);
        } else if (value instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeString(String.valueOf(entry.getKey()), sb);
                sb.append(':');
                writeJson(entry.getValue(), sb);
            }
            sb.append('}');
        } else if (value instanceof Iterable<?> iterable) {
            sb.append('[');
            boolean first = true;
            for (Object item : iterable) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeJson(item, sb);
            }
            sb.append(']');
        } else {
            writeString(value.toString(), sb);
        }
    }

    private static void writeString(String text, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
