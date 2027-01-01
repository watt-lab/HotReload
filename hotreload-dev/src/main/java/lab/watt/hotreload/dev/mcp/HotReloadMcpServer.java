package lab.watt.hotreload.dev.mcp;

import lab.watt.hotreload.dev.HotReloadCtl;
import lab.watt.hotreload.dev.HttpUrlLocator;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 基于 stdio 的 MCP（Model Context Protocol）最小实现：按行分隔的 JSON-RPC 2.0，消息体单行 JSON，
 * 不依赖任何第三方 SDK。向 AI 编码代理暴露工具：
 * {@code hotreload_status} / {@code hotreload_trigger} / {@code hotreload_last_failure}
 * 以及 {@code hotreload_push} / {@code hotreload_invoke} / {@code hotreload_groovy} /
 * {@code hotreload_sql} / {@code hotreload_find_url}。
 *
 * <p>支持方法：{@code initialize}、{@code notifications/initialized}（无响应）、{@code ping}、
 * {@code tools/list}、{@code tools/call}；未知方法返回 -32601，非法 JSON 返回 -32700，输入流结束即退出。</p>
 */
public final class HotReloadMcpServer {

    /** 默认协商的 MCP 协议版本。 */
    public static final String PROTOCOL_VERSION = "2024-11-05";
    /** MCP server 名称。 */
    public static final String SERVER_NAME = "hotreload-mcp";
    /** apply/wait 默认等待超时（毫秒）。 */
    static final long DEFAULT_TIMEOUT_MS = 15000L;
    /** 证据/控制工具单次调用 watchdog 超时（毫秒）：超时返回工具错误，不无限阻塞 stdio 线程。 */
    static volatile long DEFAULT_TOOL_TIMEOUT_MS = 30_000L;
    /** watchdog 专用线程池：守护线程，单次调用超时后中断底层任务，避免 stdio 处理线程被永久阻塞。 */
    private static final ExecutorService WATCHDOG =
            Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "hotreload-mcp-watchdog");
                thread.setDaemon(true);
                return thread;
            });

    /**
     * 调用控制接口的客户端抽象，默认使用 {@link HotReloadCtl#send(String, int)}，测试可注入替身。
     */
    @FunctionalInterface
    public interface ControlClient {
        HotReloadCtl.ControlResponse call(String action, int port) throws Exception;

        /** 带 token 的旧版动作调用。 */
        default HotReloadCtl.ControlResponse call(String action, int port, String token) throws Exception {
            return HotReloadCtl.send(action, port, token);
        }

        /** 推送类/资源（POST /reload）。 */
        default HotReloadCtl.ControlResponse push(String path, int port, String token) throws Exception {
            return HotReloadCtl.push(Path.of(path), port, token);
        }

        /** 调用类/bean 方法（POST /invoke）。 */
        default HotReloadCtl.ControlResponse invoke(String target, String method, List<String> args,
                                                    int port, String token) throws Exception {
            return HotReloadCtl.invoke(target, method, args, port, token);
        }

        /** 执行 Groovy 脚本（POST /groovy）。 */
        default HotReloadCtl.ControlResponse groovy(String script, int port, String token) throws Exception {
            return HotReloadCtl.groovy(script, port, token);
        }

        /** 查询或清理 SQL 记录（GET /sql 或 POST /sql/clear）。 */
        default HotReloadCtl.ControlResponse sql(boolean clear, int port, String token) throws Exception {
            return HotReloadCtl.sql(clear, port, token);
        }

        /** 编译 + 触发 + 等待重载完成（默认真实进程 + HTTP）。 */
        default HotReloadCtl.ApplyResult apply(List<String> buildCommand, Path cwd, int port,
                                             String token, long timeoutMs, PrintStream err) throws Exception {
            return HotReloadCtl.apply(buildCommand, cwd, port, token, timeoutMs, err);
        }

        /** 触发 + 等待重载完成（默认 HTTP）。 */
        default HotReloadCtl.ApplyResult wait(int port, String token, long timeoutMs) throws Exception {
            return HotReloadCtl.wait(port, token, timeoutMs);
        }

        /** 检查已加载类与磁盘/override 字节是否一致（GET /stale，只读）。 */
        default HotReloadCtl.ControlResponse stale(int port, String token) throws Exception {
            return HotReloadCtl.stale(port, token);
        }

        /** 结构化失败诊断（GET /diagnose，只读）。 */
        default HotReloadCtl.ControlResponse diagnose(int port, String token) throws Exception {
            return HotReloadCtl.diagnose(port, token);
        }

        /** 只读检视（GET /inspect）：类加载信息、tracked 实例数量、InitFix ledger，可选字段值。 */
        default HotReloadCtl.ControlResponse inspect(String className, Integer instanceId, String field,
                                                     int port, String token) throws Exception {
            return HotReloadCtl.inspect(className, instanceId, field, port, token);
        }
    }

    private final BufferedReader in;
    private final BufferedWriter out;
    private final ControlClient client;
    private final String version;
    private final boolean readOnly;

    /**
     * 使用默认控制接口客户端从给定输入流读取请求、向输出流写响应（非只读）。
     */
    public HotReloadMcpServer(InputStream in, OutputStream out) {
        this(in, out, HotReloadCtl::send);
    }

    /**
     * 使用自定义控制接口客户端（供测试注入）。
     */
    public HotReloadMcpServer(InputStream in, OutputStream out, ControlClient client) {
        this(in, out, client, serverVersion(), false);
    }

    /**
     * 使用自定义客户端与版本号构造。
     */
    public HotReloadMcpServer(InputStream in, OutputStream out, ControlClient client, String version) {
        this(in, out, client, version, false);
    }

    /**
     * 使用自定义客户端、版本号与只读模式构造；{@code readOnly=true} 时拒绝写工具调用。
     */
    public HotReloadMcpServer(InputStream in, OutputStream out, ControlClient client, String version,
                              boolean readOnly) {
        this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        this.out = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        this.client = client;
        this.version = version == null || version.isBlank() ? "dev" : version;
        this.readOnly = readOnly;
    }

    public static void main(String[] args) {
        boolean readOnly = resolveReadOnly(args);
        new HotReloadMcpServer(System.in, System.out, HotReloadCtl::send,
                serverVersion(), readOnly).run();
    }

    /**
     * 解析只读模式：命令行 {@code --read-only} 或环境变量 {@code HOTRELOAD_MCP_READONLY=1}（或 true）。
     */
    static boolean resolveReadOnly(String[] args) {
        if (args != null) {
            for (String arg : args) {
                if ("--read-only".equals(arg) || "--readonly".equals(arg)) {
                    return true;
                }
            }
        }
        String env = System.getenv("HOTRELOAD_MCP_READONLY");
        return "1".equals(env) || "true".equalsIgnoreCase(env);
    }

    /**
     * 逐行读取 JSON-RPC 消息并写回响应；输入流结束（EOF）后安静退出。
     */
    public void run() {
        try {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String response = handleLine(line);
                if (response != null) {
                    out.write(response);
                    out.write('\n');
                    out.flush();
                }
            }
        } catch (IOException e) {
            // stdin/stdout 关闭或管道断开：安静退出
        }
    }

    /**
     * 处理单行 JSON-RPC 消息并返回单行响应 JSON；通知（无 id）或 notifications/initialized 返回 null。
     */
    String handleLine(String line) {
        Object parsed;
        try {
            parsed = Json.parse(line);
        } catch (IllegalArgumentException e) {
            return errorResponse(null, -32700, "Parse error: " + e.getMessage());
        }
        if (!(parsed instanceof Map<?, ?> request)) {
            return errorResponse(null, -32600, "Invalid Request: expected a JSON object");
        }
        boolean notification = !request.containsKey("id");
        Object id = request.get("id");
        Object methodRaw = request.get("method");
        if (!(methodRaw instanceof String method) || method.isBlank()) {
            return errorResponse(notification ? null : id, -32600, "Invalid Request: missing method");
        }
        try {
            return switch (method) {
                case "initialize" -> resultResponse(id, initializeResult(request.get("params")));
                case "notifications/initialized" -> null;
                case "ping" -> resultResponse(id, new LinkedHashMap<>());
                case "tools/list" -> resultResponse(id, toolsListResult());
                case "tools/call" -> handleToolsCall(id, request.get("params"));
                default -> notification ? null : errorResponse(id, -32601, "Method not found: " + method);
            };
        } catch (RuntimeException e) {
            return errorResponse(id, -32603, "Internal error: " + e.getMessage());
        }
    }

    private Map<String, Object> initializeResult(Object paramsRaw) {
        String protocolVersion = PROTOCOL_VERSION;
        Map<?, ?> params = asMap(paramsRaw);
        if (params != null) {
            Object requested = params.get("protocolVersion");
            if (requested instanceof String text && !text.isBlank()) {
                protocolVersion = text;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", protocolVersion);
        result.put("capabilities", Map.of("tools", new LinkedHashMap<>()));
        result.put("serverInfo", Map.of("name", SERVER_NAME, "version", version));
        return result;
    }

    private Map<String, Object> toolsListResult() {
        List<Object> tools = new ArrayList<>();
        tools.add(tool("hotreload_status",
                "查询运行中的 HotReload agent 状态：版本、pid、重定义模式、监听目录与最近一次重载概要。"));
        tools.add(tool("hotreload_trigger",
                "触发一次监听根目录的全量 rescan，让运行中的 agent 重新检测并热重载变更。"));
        tools.add(tool("hotreload_last_failure",
                "查询最近一次热重载失败信息：失败的类/资源、失败原因与建议 hint。"));

        tools.add(toolWithSchema("hotreload_push",
                "推送本地 .class / 资源文件或目录到运行中的 agent（POST /reload）。",
                propsWith(
                        "path", stringProperty("本地 .class / .xml / .properties 等文件或目录路径"),
                        "port", portProperty(),
                        "token", tokenProperty()),
                List.of("path")));
        tools.add(toolWithSchema("hotreload_invoke",
                "调用运行中应用的指定类或 Spring bean 方法（POST /invoke）。",
                propsWith(
                        "className", stringProperty("目标类全名（与 bean 二选一）"),
                        "bean", stringProperty("Spring bean 名（与 className 二选一）"),
                        "method", stringProperty("方法名"),
                        "args", stringArrayProperty("方法参数字符串数组（可选）"),
                        "port", portProperty(),
                        "token", tokenProperty()),
                List.of("method")));
        tools.add(toolWithSchema("hotreload_groovy",
                "在运行中应用内执行 Groovy 脚本（POST /groovy）。",
                propsWith(
                        "script", stringProperty("要执行的 Groovy 脚本"),
                        "port", portProperty(),
                        "token", tokenProperty()),
                List.of("script")));
        tools.add(toolWithSchema("hotreload_sql",
                "查看或清理运行中应用记录的 SQL（GET /sql，clear=true 时 POST /sql/clear）。",
                propsWith(
                        "clear", booleanProperty("是否清理 SQL 记录（可选，默认 false）"),
                        "port", portProperty(),
                        "token", tokenProperty()),
                List.of()));
        tools.add(toolWithSchema("hotreload_find_url",
                "在本地源码中定位匹配 URL 的 controller 方法与 file:line（不访问网络）。",
                propsWith(
                        "url", stringProperty("请求 URL 或路径，支持 {id} 路径变量匹配，忽略 query"),
                        "sourceDir", stringProperty("源码目录（可选；默认 src/main/java，不存在时回退当前目录）")),
                List.of("url")));
        tools.add(toolWithSchema("hotreload_apply",
                "编译 + 触发 + 等待重载完成，返回 apply_method 摘要（hot-swap/no-change/fast-restart/refused/timeout）。",
                propsWith(
                        "buildCommand", stringArrayProperty("自定义构建命令数组（可选；默认 mvn -q -DskipTests compile）"),
                        "cwd", stringProperty("构建工作目录（可选）"),
                        "timeoutMs", integerProperty("等待重载完成的超时毫秒（可选，默认 15000）"),
                        "port", portProperty(),
                        "token", tokenProperty()),
                List.of()));
        tools.add(toolWithSchema("hotreload_wait",
                "触发 rescan 并等待重载完成（不编译），返回 apply_method 摘要。",
                propsWith(
                        "timeoutMs", integerProperty("等待重载完成的超时毫秒（可选，默认 15000）"),
                        "port", portProperty(),
                        "token", tokenProperty()),
                List.of()));
        tools.add(toolWithSchema("hotreload_check_stale",
                "检查已加载类与磁盘/override 字节是否一致，返回 stale 类名、加载器、摘要或原因（只读）。",
                propsWith(
                        "port", portProperty(),
                        "token", tokenProperty()),
                List.of()));
        tools.add(toolWithSchema("hotreload_diagnose",
                "结构化失败诊断：last failure、rejected outcomes、failure hints、异常摘要/堆栈截断、InitFix ledger 失败记录与重启建议（只读）。",
                propsWith(
                        "port", portProperty(),
                        "token", tokenProperty()),
                List.of()));
        tools.add(toolWithSchema("hotreload_inspect",
                "只读检视：类加载信息、tracked 实例数量、InitFix ledger，可选读取指定实例字段值（异常隔离）。",
                propsWith(
                        "className", stringProperty("目标类全名（可选；省略时返回概要）"),
                        "instanceId", integerProperty("tracked 实例序号（可选，从 0 起）"),
                        "field", stringProperty("实例字段名（可选；与 instanceId 同时指定时读取该字段值）"),
                        "port", portProperty(),
                        "token", tokenProperty()),
                List.of()));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tools", tools);
        return result;
    }

    private static Map<String, Object> tool(String name, String description) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("port", portProperty());
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", name);
        tool.put("description", description);
        tool.put("inputSchema", schema(properties, List.of()));
        return tool;
    }

    private static Map<String, Object> toolWithSchema(String name, String description,
                                                      Map<String, Object> properties, List<String> required) {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", name);
        tool.put("description", description);
        tool.put("inputSchema", schema(properties, required));
        return tool;
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> inputSchema = new LinkedHashMap<>();
        inputSchema.put("type", "object");
        inputSchema.put("properties", properties);
        if (required != null && !required.isEmpty()) {
            inputSchema.put("required", required);
        }
        return inputSchema;
    }

    private static Map<String, Object> propsWith(Object... keyValues) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            properties.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return properties;
    }

    private static Map<String, Object> portProperty() {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", "integer");
        property.put("description", "HotReload 本地控制接口端口（可选；默认取 HOTRELOAD_CONTROL_PORT 或 17865）");
        return property;
    }

    private static Map<String, Object> tokenProperty() {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", "string");
        property.put("description", "控制接口 token（可选；也可用 HOTRELOAD_CONTROL_TOKEN，发送 X-HotReload-Token 头）");
        return property;
    }

    private static Map<String, Object> stringProperty(String description) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", "string");
        property.put("description", description);
        return property;
    }

    private static Map<String, Object> booleanProperty(String description) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", "boolean");
        property.put("description", description);
        return property;
    }

    private static Map<String, Object> stringArrayProperty(String description) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", "array");
        property.put("description", description);
        Map<String, Object> items = new LinkedHashMap<>();
        items.put("type", "string");
        property.put("items", items);
        return property;
    }

    private static Map<String, Object> integerProperty(String description) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", "integer");
        property.put("description", description);
        return property;
    }

    private String handleToolsCall(Object id, Object paramsRaw) {
        Map<?, ?> params = asMap(paramsRaw);
        if (params == null) {
            return errorResponse(id, -32602, "Invalid params: expected an object");
        }
        Object nameRaw = params.get("name");
        if (!(nameRaw instanceof String name) || name.isBlank()) {
            return errorResponse(id, -32602, "Invalid params: missing tool name");
        }
        Map<?, ?> arguments;
        try {
            arguments = resolveArguments(params.get("arguments"));
        } catch (IllegalArgumentException e) {
            return errorResponse(id, -32602, "Invalid params: " + e.getMessage());
        }
        String action = switch (name) {
            case "hotreload_status" -> "status";
            case "hotreload_trigger" -> "trigger";
            case "hotreload_last_failure" -> "last-failure";
            default -> null;
        };
        // 只读模式：拒绝写工具（含 legacy trigger），在 legacy 路由之前拦截
        if (readOnly && isWriteTool(name, arguments)) {
            return readOnlyReject(id, name);
        }
        if (action != null) {
            return handleLegacyTool(id, action, arguments);
        }
        try {
            return switch (name) {
                case "hotreload_push" -> handlePush(id, arguments);
                case "hotreload_invoke" -> handleInvoke(id, arguments);
                case "hotreload_groovy" -> handleGroovy(id, arguments);
                case "hotreload_sql" -> handleSql(id, arguments);
                case "hotreload_find_url" -> handleFindUrl(id, arguments);
                case "hotreload_apply" -> handleApply(id, arguments);
                case "hotreload_wait" -> handleWait(id, arguments);
                case "hotreload_check_stale" -> handleStale(id, arguments);
                case "hotreload_diagnose" -> handleDiagnose(id, arguments);
                case "hotreload_inspect" -> handleInspect(id, arguments);
                default -> errorResponse(id, -32602, "Unknown tool: " + name);
            };
        } catch (IllegalArgumentException e) {
            return errorResponse(id, -32602, "Invalid params: " + e.getMessage());
        }
    }

    /** 只读模式下视为写操作的写工具集合（trigger/apply/wait/push/invoke/groovy，sql clear）。 */
    private static boolean isWriteTool(String name, Map<?, ?> arguments) {
        return switch (name) {
            case "hotreload_trigger", "hotreload_apply", "hotreload_wait",
                 "hotreload_push", "hotreload_invoke", "hotreload_groovy" -> true;
            case "hotreload_sql" -> Boolean.TRUE.equals(arguments.get("clear"));
            default -> false;
        };
    }

    /** 只读模式拒绝写工具：返回 isError=true 的工具结果（不执行任何写操作）。 */
    private static String readOnlyReject(Object id, String name) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(textContent("只读模式（--read-only / HOTRELOAD_MCP_READONLY=1）已拒绝写工具调用: "
                + name + "；仅允许 status/last_failure/check_stale/diagnose/inspect/find_url 等只读工具。")));
        result.put("isError", true);
        return resultResponse(id, result);
    }

    private String handleLegacyTool(Object id, String action, Map<?, ?> arguments) {
        int port;
        String token;
        try {
            port = resolveToolPort(arguments);
            token = resolveToolToken(arguments);
        } catch (IllegalArgumentException e) {
            return errorResponse(id, -32602, "Invalid params: " + e.getMessage());
        }
        try {
            HotReloadCtl.ControlResponse response = token == null
                    ? client.call(action, port)
                    : client.call(action, port, token);
            return toolResponse(id, response);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return toolError(id, "请求被中断: " + describe(e));
        } catch (Exception e) {
            return toolError(id, "无法连接 HotReload 控制接口 http://" + HotReloadCtl.HOST + ":" + port
                    + "（" + describe(e) + "）。请确认应用已通过 -D" + HotReloadCtl.PORT_CONFIG_KEY
                    + "=" + port + " 启动。");
        }
    }

    private String handlePush(Object id, Map<?, ?> arguments) {
        String path = requireString(arguments, "path");
        int port = resolveToolPort(arguments);
        String token = resolveToolToken(arguments);
        return executeControlTool(id, "hotreload_push", port,
                () -> client.push(path, port, token));
    }

    private String handleInvoke(Object id, Map<?, ?> arguments) {
        String className = optionalString(arguments, "className");
        String bean = optionalString(arguments, "bean");
        String method = requireString(arguments, "method");
        if (className == null && bean == null) {
            throw new IllegalArgumentException("missing required argument: className or bean");
        }
        if (className != null && bean != null) {
            throw new IllegalArgumentException("provide either className or bean, not both");
        }
        List<String> args = resolveArgs(arguments.get("args"));
        int port = resolveToolPort(arguments);
        String token = resolveToolToken(arguments);
        String target = bean != null ? "@" + bean : className;
        return executeControlTool(id, "hotreload_invoke", port,
                () -> client.invoke(target, method, args, port, token));
    }

    private String handleGroovy(Object id, Map<?, ?> arguments) {
        String script = requireString(arguments, "script");
        int port = resolveToolPort(arguments);
        String token = resolveToolToken(arguments);
        return executeControlTool(id, "hotreload_groovy", port,
                () -> client.groovy(script, port, token));
    }

    private String handleSql(Object id, Map<?, ?> arguments) {
        boolean clear = resolveBoolean(arguments.get("clear"), "clear");
        int port = resolveToolPort(arguments);
        String token = resolveToolToken(arguments);
        return executeControlTool(id, "hotreload_sql", port,
                () -> client.sql(clear, port, token));
    }

    private String handleFindUrl(Object id, Map<?, ?> arguments) {
        String url = requireString(arguments, "url");
        String sourceDirRaw = optionalString(arguments, "sourceDir");
        Path sourceDir = sourceDirRaw == null
                ? HttpUrlLocator.defaultSourceDir()
                : Path.of(sourceDirRaw);
        try {
            List<HttpUrlLocator.Match> matches = HttpUrlLocator.find(sourceDir, url);
            if (matches.isEmpty()) {
                return toolError(id, "未找到匹配的 controller 方法: " + url
                        + "（源码目录: " + sourceDir.toAbsolutePath().normalize() + "）");
            }
            StringBuilder text = new StringBuilder();
            for (HttpUrlLocator.Match match : matches) {
                if (text.length() > 0) {
                    text.append('\n');
                }
                text.append(HttpUrlLocator.format(match));
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("content", List.of(textContent(text.toString())));
            result.put("isError", false);
            return resultResponse(id, result);
        } catch (IOException | RuntimeException e) {
            return toolError(id, "查找 controller 方法失败: " + describe(e));
        }
    }

    private String handleApply(Object id, Map<?, ?> arguments) {
        List<String> buildCommand = resolveStringArray(arguments, "buildCommand");
        String cwdRaw = optionalString(arguments, "cwd");
        Path cwd = cwdRaw == null ? null : Path.of(cwdRaw);
        long timeoutMs = resolveLong(arguments, "timeoutMs", DEFAULT_TIMEOUT_MS);
        int port = resolveToolPort(arguments);
        String token = resolveToolToken(arguments);
        HotReloadCtl.ApplyResult result;
        try {
            result = callWithWatchdog(() -> client.apply(buildCommand, cwd, port, token, timeoutMs,
                    System.err), Math.max(timeoutMs, DEFAULT_TOOL_TIMEOUT_MS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return toolError(id, "请求被中断: " + describe(e));
        } catch (Exception e) {
            return toolError(id, "调用 hotreload_apply 失败（控制接口 http://" + HotReloadCtl.HOST + ":"
                    + port + "，请确认应用已通过 -D" + HotReloadCtl.PORT_CONFIG_KEY + "=" + port
                    + " 启动）: " + describe(e));
        }
        return applyToolResponse(id, result);
    }

    private String handleWait(Object id, Map<?, ?> arguments) {
        long timeoutMs = resolveLong(arguments, "timeoutMs", DEFAULT_TIMEOUT_MS);
        int port = resolveToolPort(arguments);
        String token = resolveToolToken(arguments);
        HotReloadCtl.ApplyResult result;
        try {
            result = callWithWatchdog(() -> client.wait(port, token, timeoutMs),
                    Math.max(timeoutMs, DEFAULT_TOOL_TIMEOUT_MS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return toolError(id, "请求被中断: " + describe(e));
        } catch (Exception e) {
            return toolError(id, "调用 hotreload_wait 失败（控制接口 http://" + HotReloadCtl.HOST + ":"
                    + port + "，请确认应用已通过 -D" + HotReloadCtl.PORT_CONFIG_KEY + "=" + port
                    + " 启动）: " + describe(e));
        }
        return applyToolResponse(id, result);
    }

    private String handleStale(Object id, Map<?, ?> arguments) {
        int port = resolveToolPort(arguments);
        String token = resolveToolToken(arguments);
        return executeControlTool(id, "hotreload_check_stale", port,
                () -> client.stale(port, token));
    }

    private String handleDiagnose(Object id, Map<?, ?> arguments) {
        int port = resolveToolPort(arguments);
        String token = resolveToolToken(arguments);
        return executeControlTool(id, "hotreload_diagnose", port,
                () -> client.diagnose(port, token));
    }

    private String handleInspect(Object id, Map<?, ?> arguments) {
        String className = optionalString(arguments, "className");
        Integer instanceId = resolveOptionalInt(arguments, "instanceId");
        String field = optionalString(arguments, "field");
        int port = resolveToolPort(arguments);
        String token = resolveToolToken(arguments);
        return executeControlTool(id, "hotreload_inspect", port,
                () -> client.inspect(className, instanceId, field, port, token));
    }

    private static Integer resolveOptionalInt(Map<?, ?> arguments, String key) {
        Object raw = arguments.get(key);
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number number) {
            return number.intValue();
        }
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                // 落到 null：仅返回类信息
            }
        }
        return null;
    }

    private static String applyToolResponse(Object id, HotReloadCtl.ApplyResult result) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", List.of(textContent(result.summaryLine())));
        payload.put("isError", result.exitCode() != 0);
        payload.put("applyMethod", result.applyMethod());
        payload.put("exitCode", result.exitCode());
        return resultResponse(id, payload);
    }

    private static List<String> resolveStringArray(Map<?, ?> arguments, String key) {
        Object raw = arguments.get(key);
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException(key + " must be an array");
        }
        List<String> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof String text) {
                result.add(text);
            } else if (item instanceof Number || item instanceof Boolean) {
                result.add(String.valueOf(item));
            } else {
                throw new IllegalArgumentException(key + " elements must be strings");
            }
        }
        return result;
    }

    private static long resolveLong(Map<?, ?> arguments, String key, long fallback) {
        Object raw = arguments.get(key);
        if (raw == null) {
            return fallback;
        }
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof String text) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                // 落到回退值
            }
        }
        return fallback;
    }

    @FunctionalInterface
    private interface ControlCall {
        HotReloadCtl.ControlResponse call() throws Exception;
    }

    private String executeControlTool(Object id, String toolName, int port, ControlCall call) {
        try {
            HotReloadCtl.ControlResponse response = callWithWatchdog(call::call, DEFAULT_TOOL_TIMEOUT_MS);
            return toolResponse(id, response);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return toolError(id, "请求被中断: " + describe(e));
        } catch (Exception e) {
            return toolError(id, "调用 " + toolName + " 失败（控制接口 http://" + HotReloadCtl.HOST + ":"
                    + port + "，请确认应用已通过 -D" + HotReloadCtl.PORT_CONFIG_KEY + "=" + port
                    + " 启动）: " + describe(e));
        }
    }

    /**
     * watchdog 包装：在守护线程执行控制调用并有界等待；超时后中断底层任务并抛出 TimeoutException，
     * 避免某个控制接口无响应时永久阻塞 stdio 处理线程。
     */
    private static <T> T callWithWatchdog(Callable<T> call, long timeoutMs) throws Exception {
        java.util.concurrent.Future<T> future = WATCHDOG.submit(call);
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            throw e;
        }
    }

    private static String toolResponse(Object id, HotReloadCtl.ControlResponse response) {
        String body = response.body() == null ? "" : response.body();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(textContent(body)));
        result.put("isError", !response.ok());
        return resultResponse(id, result);
    }

    private static String toolError(Object id, String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(textContent(message)));
        result.put("isError", true);
        return resultResponse(id, result);
    }

    private static Map<String, Object> textContent(String text) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("type", "text");
        content.put("text", text);
        return content;
    }

    private static Map<?, ?> resolveArguments(Object argumentsRaw) {
        if (argumentsRaw == null) {
            return Map.of();
        }
        if (!(argumentsRaw instanceof Map<?, ?> arguments)) {
            throw new IllegalArgumentException("arguments must be an object");
        }
        return arguments;
    }

    private static int resolveToolPort(Object argumentsRaw) {
        if (argumentsRaw == null) {
            return HotReloadCtl.resolveConfiguredPort();
        }
        if (!(argumentsRaw instanceof Map<?, ?> arguments)) {
            throw new IllegalArgumentException("arguments must be an object");
        }
        Object portRaw = arguments.get("port");
        if (portRaw == null) {
            return HotReloadCtl.resolveConfiguredPort();
        }
        if (portRaw instanceof Number number) {
            double value = number.doubleValue();
            long rounded = Math.round(value);
            if (value != (double) rounded || rounded < 1 || rounded > 65535) {
                throw new IllegalArgumentException("port out of range (1-65535): " + portRaw);
            }
            return (int) rounded;
        }
        if (portRaw instanceof String text) {
            if (text.isBlank()) {
                return HotReloadCtl.resolveConfiguredPort();
            }
            return HotReloadCtl.parsePort(text);
        }
        throw new IllegalArgumentException("port must be an integer");
    }

    private static String resolveToolToken(Map<?, ?> arguments) {
        Object tokenRaw = arguments.get("token");
        if (tokenRaw == null) {
            return null;
        }
        if (!(tokenRaw instanceof String text)) {
            throw new IllegalArgumentException("token must be a string");
        }
        return text.isBlank() ? null : text.trim();
    }

    private static String requireString(Map<?, ?> arguments, String key) {
        Object raw = arguments.get(key);
        if (raw == null) {
            throw new IllegalArgumentException("missing required argument: " + key);
        }
        if (!(raw instanceof String text)) {
            throw new IllegalArgumentException(key + " must be a string");
        }
        if (text.isBlank()) {
            throw new IllegalArgumentException(key + " must not be empty");
        }
        return text;
    }

    private static String optionalString(Map<?, ?> arguments, String key) {
        Object raw = arguments.get(key);
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof String text)) {
            throw new IllegalArgumentException(key + " must be a string");
        }
        return text.isBlank() ? null : text;
    }

    private static List<String> resolveArgs(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("args must be an array");
        }
        List<String> args = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof String text) {
                args.add(text);
            } else if (item instanceof Number || item instanceof Boolean) {
                args.add(String.valueOf(item));
            } else {
                throw new IllegalArgumentException("args elements must be strings");
            }
        }
        return args;
    }

    private static boolean resolveBoolean(Object raw, String key) {
        if (raw == null) {
            return false;
        }
        if (raw instanceof Boolean bool) {
            return bool;
        }
        if (raw instanceof String text) {
            if ("true".equalsIgnoreCase(text.trim())) {
                return true;
            }
            if ("false".equalsIgnoreCase(text.trim())) {
                return false;
            }
        }
        throw new IllegalArgumentException(key + " must be a boolean");
    }

    private static Map<?, ?> asMap(Object value) {
        return value instanceof Map<?, ?> map ? map : null;
    }

    private static String resultResponse(Object id, Object result) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.put("result", result);
        return Json.stringify(response);
    }

    private static String errorResponse(Object id, int code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.put("error", error);
        return Json.stringify(response);
    }

    private static String serverVersion() {
        Package pkg = HotReloadMcpServer.class.getPackage();
        String value = pkg == null ? null : pkg.getImplementationVersion();
        return value == null || value.isBlank() ? "dev" : value;
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        if (message == null || message.isBlank()) {
            return t.getClass().getSimpleName();
        }
        return t.getClass().getSimpleName() + ": " + message;
    }
}
