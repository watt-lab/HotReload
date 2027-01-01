package lab.watt.hotreload.dev;

import lab.watt.hotreload.dev.mcp.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * HotReload 控制接口命令行客户端：查询运行中 agent 的状态、触发一次全量 rescan、取回最近一次失败信息，
 * 以及推送类/资源、调用方法、执行 Groovy、查看/清理 SQL 记录和按 URL 定位 controller 方法。
 *
 * <p>用法：{@code hotreload-ctl <status|trigger|last-failure|push|invoke|groovy|sql|find-url> [options]}。
 * 端口优先级：位置参数 port / {@code --port} / {@code --ports} &gt; 系统属性 HOTRELOAD_CONTROL_PORT
 * / hotreload.control-port &gt; 环境变量 HOTRELOAD_CONTROL_PORT &gt; 默认 17865。
 * 控制接口 token 可通过 {@code --token} 或系统属性 / 环境变量 HOTRELOAD_CONTROL_TOKEN 指定，
 * 发送时附加 {@code X-HotReload-Token} 请求头。</p>
 */
public final class HotReloadCtl {

    /** 控制接口默认端口。 */
    public static final int DEFAULT_PORT = 17865;
    /** 端口环境变量名。 */
    public static final String PORT_PROPERTY = "HOTRELOAD_CONTROL_PORT";
    /** agent 侧对应的配置键（-Dhotreload.control-port）。 */
    public static final String PORT_CONFIG_KEY = "hotreload.control-port";
    /** 控制接口 token 的环境变量 / 系统属性名。 */
    public static final String TOKEN_PROPERTY = "HOTRELOAD_CONTROL_TOKEN";
    /** 控制接口 token 请求头。 */
    public static final String TOKEN_HEADER = "X-HotReload-Token";
    /** 控制接口仅绑定本地回环地址。 */
    public static final String HOST = "127.0.0.1";
    /** compile 子命令未提供构建命令时的默认命令。 */
    static final List<String> DEFAULT_COMPILE_COMMAND = List.of("mvn", "-q", "-DskipTests", "compile");
    /** apply/wait 默认等待超时（毫秒）。 */
    static final long DEFAULT_TIMEOUT_MS = 15000L;

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
    private static final PrintStream DISCARD = new PrintStream(OutputStream.nullOutputStream(), true,
            StandardCharsets.UTF_8);

    /**
     * 构建命令执行器抽象：默认用 ProcessBuilder 执行真实命令，测试可注入替身验证成功/失败分支。
     */
    @FunctionalInterface
    interface BuildRunner {
        int run(List<String> command, Path workingDirectory, PrintStream out, PrintStream err)
                throws IOException, InterruptedException;
    }

    /** 控制接口 HTTP 响应。 */
    public record ControlResponse(int statusCode, String body) {
        /** HTTP 状态码是否表示成功（2xx）。 */
        public boolean ok() {
            return statusCode >= 200 && statusCode < 300;
        }
    }

    /** apply/wait 结果：退出码、apply_method、一行摘要与原因。 */
    public record ApplyResult(int exitCode, String applyMethod, String summaryLine, String reason) {
    }

    private HotReloadCtl() {
    }

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) {
            System.exit(code);
        }
    }

    /**
     * 执行命令行并返回退出码：0 成功，1 请求/IO 失败，2 参数错误。不调用 System.exit，便于测试直接调用。
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, out, err, HotReloadCtl::runBuildProcess);
    }

    /**
     * 带可注入构建命令执行器的入口（包内可见，供测试替换 compile 的真实进程执行）。
     */
    static int run(String[] args, PrintStream out, PrintStream err, BuildRunner buildRunner) {
        if (args == null || args.length == 0) {
            printUsage(err);
            return 2;
        }
        for (String arg : args) {
            if ("--".equals(arg)) {
                break;
            }
            if ("-h".equals(arg) || "--help".equals(arg)) {
                printUsage(out);
                return 0;
            }
        }
        String action = normalizeAction(args[0]);
        if (action == null) {
            err.println("[hotreload-ctl] unknown command: " + args[0]);
            printUsage(err);
            return 2;
        }
        CliOptions options;
        try {
            options = parseOptions(action, args);
        } catch (UsageException e) {
            err.println("[hotreload-ctl] " + e.getMessage());
            printUsage(err);
            return 2;
        }
        try {
            return execute(action, options, out, err, buildRunner);
        } catch (UsageException e) {
            err.println("[hotreload-ctl] " + e.getMessage());
            return 2;
        } catch (IllegalArgumentException e) {
            err.println("[hotreload-ctl] invalid arguments: " + e.getMessage());
            return 2;
        }
    }

    /**
     * 向本地控制接口发起旧版动作请求（status / trigger / last-failure）并返回响应；连接失败抛出 IOException。
     *
     * @param action status / trigger / last-failure
     * @param port   控制接口端口
     */
    public static ControlResponse send(String action, int port) throws IOException, InterruptedException {
        return send(action, port, null);
    }

    /**
     * 向本地控制接口发起旧版动作请求，可显式指定 token（为空时回退到系统属性/环境变量）。
     */
    public static ControlResponse send(String action, int port, String token) throws IOException, InterruptedException {
        String normalized = normalizeAction(action);
        if (normalized == null || pathOfLegacy(normalized) == null) {
            throw new IllegalArgumentException("unknown action: " + action);
        }
        String path = pathOfLegacy(normalized);
        if ("trigger".equals(normalized)) {
            return request("POST", path, port, null, token);
        }
        return request("GET", path, port, null, token);
    }

    /**
     * 向本地控制接口发起任意 HTTP 请求并返回响应文本；token 为空时回退到系统属性/环境变量。
     */
    public static ControlResponse request(String method, String path, int port, String body, String token)
            throws IOException, InterruptedException {
        if (method == null || method.isBlank()) {
            throw new IllegalArgumentException("method is required");
        }
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        validatePortRange(port);
        URI uri = URI.create("http://" + HOST + ":" + port + path);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json");
        String effectiveToken = resolveToken(token);
        if (effectiveToken != null) {
            builder.header(TOKEN_HEADER, effectiveToken);
        }
        String upperMethod = method.trim().toUpperCase(Locale.ROOT);
        if (body != null) {
            builder.header("Content-Type", "application/json; charset=utf-8");
            builder.method(upperMethod, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else if ("POST".equals(upperMethod)) {
            builder.POST(HttpRequest.BodyPublishers.noBody());
        } else if ("GET".equals(upperMethod)) {
            builder.GET();
        } else {
            builder.method(upperMethod, HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<String> response = CLIENT.send(builder.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        String responseBody = response.body() == null ? "" : response.body();
        return new ControlResponse(response.statusCode(), responseBody);
    }

    /**
     * 扫描路径生成 /reload 请求体 JSON：目录递归收集 .class 与资源，单文件按扩展名归类。
     */
    public static String buildPushPayload(Path path) throws IOException {
        if (path == null) {
            throw new IOException("path is required");
        }
        Path normalized = path.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) {
            throw new IOException("path not found: " + path);
        }
        List<Map<String, Object>> classes = new ArrayList<>();
        List<Map<String, Object>> resources = new ArrayList<>();
        if (Files.isDirectory(normalized)) {
            List<Path> files = List.of();
            try (Stream<Path> walk = Files.walk(normalized)) {
                files = walk.filter(Files::isRegularFile)
                        .sorted(Comparator.comparing(p -> relativePath(normalized, p)))
                        .toList();
            }
            for (Path file : files) {
                String relative = relativePath(normalized, file);
                if (relative.endsWith(".class")) {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("name", deriveClassName(file, normalized));
                    entry.put("bytes", base64(file));
                    classes.add(entry);
                } else {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("path", relative);
                    entry.put("bytes", base64(file));
                    resources.add(entry);
                }
            }
        } else {
            String fileName = normalized.getFileName().toString();
            if (fileName.endsWith(".class")) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("name", deriveClassName(normalized, null));
                entry.put("bytes", base64(normalized));
                classes.add(entry);
            } else {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("path", fileName);
                entry.put("bytes", base64(normalized));
                resources.add(entry);
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("classes", classes);
        payload.put("resources", resources);
        return Json.stringify(payload);
    }

    private static String relativePath(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    private static String base64(Path file) throws IOException {
        return Base64.getEncoder().encodeToString(Files.readAllBytes(file));
    }

    /**
     * class 名推导：优先取路径中最后一个 {@code classes} 段之后的相对路径（覆盖 target/classes），
     * 否则回退到传入根目录相对路径或文件名。
     */
    static String deriveClassName(Path classFile, Path fallbackRoot) {
        Path absolute = classFile.toAbsolutePath().normalize();
        int classesIndex = -1;
        for (int i = 0; i < absolute.getNameCount(); i++) {
            if ("classes".equals(absolute.getName(i).toString())) {
                classesIndex = i;
            }
        }
        Path relative;
        if (classesIndex >= 0 && classesIndex + 1 < absolute.getNameCount()) {
            relative = absolute.subpath(classesIndex + 1, absolute.getNameCount());
        } else if (fallbackRoot != null) {
            Path root = fallbackRoot.toAbsolutePath().normalize();
            relative = absolute.startsWith(root) ? root.relativize(absolute) : absolute.getFileName();
        } else {
            relative = absolute.getFileName();
        }
        String name = relative.toString().replace('\\', '/').replace('/', '.');
        if (name.endsWith(".class")) {
            name = name.substring(0, name.length() - ".class".length());
        }
        return name;
    }

    /**
     * 发送已构建好的 /reload payload 到指定端口。
     */
    public static ControlResponse pushPayload(String payload, int port, String token)
            throws IOException, InterruptedException {
        return request("POST", "/reload", port, payload, token);
    }

    /**
     * 构建路径 payload 并推送到指定端口（POST /reload）。
     */
    public static ControlResponse push(Path path, int port, String token) throws IOException, InterruptedException {
        return pushPayload(buildPushPayload(path), port, token);
    }

    /**
     * 调用指定类 / bean 的方法（POST /invoke）；target 以 @ 开头表示 bean 名（或 bean 类型名）。
     * args 元素可为字符串、数字、布尔、null 或数组，按原样写入 JSON 请求体。
     */
    public static ControlResponse invoke(String target, String method, List<?> args, int port, String token)
            throws IOException, InterruptedException {
        if (target == null || target.isBlank()) {
            throw new IllegalArgumentException("target is required");
        }
        if (method == null || method.isBlank()) {
            throw new IllegalArgumentException("method is required");
        }
        String trimmedTarget = target.trim();
        List<?> safeArgs = args == null ? List.of() : new ArrayList<>(args);
        Map<String, Object> payload = new LinkedHashMap<>();
        if (trimmedTarget.startsWith("@")) {
            String bean = trimmedTarget.substring(1).trim();
            if (bean.isEmpty()) {
                throw new IllegalArgumentException("bean name is required after '@'");
            }
            payload.put("bean", bean);
        } else {
            payload.put("className", trimmedTarget);
        }
        payload.put("method", method.trim());
        payload.put("args", safeArgs);
        return request("POST", "/invoke", port, Json.stringify(payload), token);
    }

    /**
     * 执行 Groovy 脚本（POST /groovy）。
     */
    public static ControlResponse groovy(String script, int port, String token)
            throws IOException, InterruptedException {
        if (script == null) {
            throw new IllegalArgumentException("script is required");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("script", script);
        return request("POST", "/groovy", port, Json.stringify(payload), token);
    }

    /**
     * 查看 SQL 记录（GET /sql）或清理记录（POST /sql/clear）。
     */
    public static ControlResponse sql(boolean clear, int port, String token)
            throws IOException, InterruptedException {
        if (clear) {
            return request("POST", "/sql/clear", port, null, token);
        }
        return request("GET", "/sql", port, null, token);
    }

    /**
     * 检查已加载类与磁盘/override 字节是否一致（GET /stale，只读）。
     */
    public static ControlResponse stale(int port, String token)
            throws IOException, InterruptedException {
        return request("GET", "/stale", port, null, token);
    }

    /**
     * 结构化失败诊断（GET /diagnose，只读）：last failure、rejected outcomes、failure hints、
     * InitFix ledger 失败记录与重启建议。
     */
    public static ControlResponse diagnose(int port, String token)
            throws IOException, InterruptedException {
        return request("GET", "/diagnose", port, null, token);
    }

    /**
     * 只读检视（GET /inspect）：类加载信息、tracked 实例数量、InitFix ledger，可选字段值。
     */
    public static ControlResponse inspect(String className, Integer instanceId, String field,
                                          int port, String token)
            throws IOException, InterruptedException {
        StringBuilder query = new StringBuilder();
        if (className != null && !className.isBlank()) {
            query.append("className=").append(urlEncode(className));
        }
        if (instanceId != null) {
            query.append(query.length() > 0 ? "&" : "").append("instanceId=").append(instanceId);
        }
        if (field != null && !field.isBlank()) {
            query.append(query.length() > 0 ? "&" : "").append("field=").append(urlEncode(field));
        }
        String path = "/inspect" + (query.length() > 0 ? "?" + query : "");
        return request("GET", path, port, null, token);
    }

    /**
     * 枚举类或 Spring bean 的方法签名（GET /list-methods，只读）。
     */
    public static ControlResponse listMethods(String className, String bean, int port, String token)
            throws IOException, InterruptedException {
        StringBuilder query = new StringBuilder();
        if (className != null && !className.isBlank()) {
            query.append("className=").append(urlEncode(className));
        }
        if (bean != null && !bean.isBlank()) {
            if (query.length() > 0) {
                query.append("&");
            }
            query.append("bean=").append(urlEncode(bean));
        }
        return request("GET", "/list-methods?" + query, port, null, token);
    }

    private static String urlEncode(String text) {
        try {
            return java.net.URLEncoder.encode(text, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return text;
        }
    }

    /**
     * 解析显式端口参数（1..65535），非法值抛出 IllegalArgumentException。
     */
    public static int parsePort(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("port is empty");
        }
        int port;
        try {
            port = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("not a number: " + raw.trim());
        }
        validatePortRange(port);
        return port;
    }

    private static void validatePortRange(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port out of range (1-65535): " + port);
        }
    }

    /**
     * 解析未显式指定端口时的端口：系统属性 HOTRELOAD_CONTROL_PORT / hotreload.control-port
     * &gt; 环境变量 HOTRELOAD_CONTROL_PORT &gt; 默认 17865；非法值忽略并继续回退。
     */
    public static int resolveConfiguredPort() {
        for (String key : new String[]{PORT_PROPERTY, PORT_CONFIG_KEY}) {
            Integer port = tryParsePort(System.getProperty(key));
            if (port != null) {
                return port;
            }
        }
        Integer env = tryParsePort(System.getenv(PORT_PROPERTY));
        if (env != null) {
            return env;
        }
        return DEFAULT_PORT;
    }

    /**
     * 解析 token：显式参数优先，其次系统属性 / 环境变量 HOTRELOAD_CONTROL_TOKEN；未配置返回 null。
     */
    public static String resolveConfiguredToken() {
        String prop = System.getProperty(TOKEN_PROPERTY);
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        String env = System.getenv(TOKEN_PROPERTY);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        return null;
    }

    private static String resolveToken(String explicit) {
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim();
        }
        return resolveConfiguredToken();
    }

    private static Integer tryParsePort(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return parsePort(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String normalizeAction(String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "status" -> "status";
            case "trigger" -> "trigger";
            case "last-failure", "last_failure" -> "last-failure";
            case "push" -> "push";
            case "invoke" -> "invoke";
            case "groovy" -> "groovy";
            case "sql" -> "sql";
            case "find-url", "find_url" -> "find-url";
            case "list-methods", "list_methods" -> "list-methods";
            case "compile" -> "compile";
            case "apply" -> "apply";
            case "wait" -> "wait";
            case "setup", "install" -> "setup";
            default -> null;
        };
    }

    private static String pathOfLegacy(String action) {
        return switch (action) {
            case "status" -> "/status";
            case "trigger" -> "/trigger";
            case "last-failure" -> "/last-failure";
            default -> null;
        };
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        if (message == null || message.isBlank()) {
            if (t instanceof java.net.ConnectException) {
                return t.getClass().getSimpleName() + ": connection refused";
            }
            return t.getClass().getSimpleName();
        }
        return t.getClass().getSimpleName() + ": " + message;
    }

    private static final class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }

    private static final class CliOptions {
        String action;
        List<String> positionals = new ArrayList<>();
        List<String> commandArgs = new ArrayList<>();
        List<Integer> optionPorts = new ArrayList<>();
        boolean sawPortOption;
        boolean sawPortsOption;
        String token;
        boolean clear;
        String cwd;
        String argsJson;
        boolean wait;
        long timeoutMs = DEFAULT_TIMEOUT_MS;
        boolean json;
        String project;
        boolean global;
        String jar;

        List<Integer> resolvePorts() {
            if (!optionPorts.isEmpty()) {
                return optionPorts;
            }
            return List.of(resolveConfiguredPort());
        }
    }

    private static CliOptions parseOptions(String action, String[] args) {
        CliOptions options = new CliOptions();
        options.action = action;
        boolean endOfOptions = false;
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if (endOfOptions) {
                if ("compile".equals(action) || "apply".equals(action)) {
                    options.commandArgs.add(arg);
                } else {
                    options.positionals.add(arg);
                }
                continue;
            }
            if ("--".equals(arg)) {
                endOfOptions = true;
                continue;
            }
            if ("--port".equals(arg)) {
                String value = requireOptionValue(args, i, "--port");
                i++;
                if (options.sawPortsOption) {
                    throw new UsageException("cannot use both --port and --ports");
                }
                options.sawPortOption = true;
                options.optionPorts.add(parseOptionPort(value));
                continue;
            }
            if (arg.startsWith("--port=")) {
                if (options.sawPortsOption) {
                    throw new UsageException("cannot use both --port and --ports");
                }
                options.sawPortOption = true;
                options.optionPorts.add(parseOptionPort(arg.substring("--port=".length())));
                continue;
            }
            if ("--ports".equals(arg)) {
                String value = requireOptionValue(args, i, "--ports");
                i++;
                if (options.sawPortOption) {
                    throw new UsageException("cannot use both --port and --ports");
                }
                options.sawPortsOption = true;
                options.optionPorts.addAll(parsePortList(value));
                continue;
            }
            if (arg.startsWith("--ports=")) {
                if (options.sawPortOption) {
                    throw new UsageException("cannot use both --port and --ports");
                }
                options.sawPortsOption = true;
                options.optionPorts.addAll(parsePortList(arg.substring("--ports=".length())));
                continue;
            }
            if ("--token".equals(arg)) {
                String value = requireOptionValue(args, i, "--token");
                i++;
                if (value.isBlank()) {
                    throw new UsageException("token must not be empty");
                }
                options.token = value.trim();
                continue;
            }
            if (arg.startsWith("--token=")) {
                String value = arg.substring("--token=".length());
                if (value.isBlank()) {
                    throw new UsageException("token must not be empty");
                }
                options.token = value.trim();
                continue;
            }
            if ("--clear".equals(arg)) {
                options.clear = true;
                continue;
            }
            if ("--wait".equals(arg)) {
                if (!"compile".equals(action) && !"apply".equals(action) && !"wait".equals(action)) {
                    throw new UsageException("--wait is only supported by compile/apply/wait");
                }
                options.wait = true;
                continue;
            }
            if ("--timeout".equals(arg)) {
                if (!"compile".equals(action) && !"apply".equals(action) && !"wait".equals(action)) {
                    throw new UsageException("--timeout is only supported by compile/apply/wait");
                }
                String value = requireOptionValue(args, i, "--timeout");
                i++;
                options.timeoutMs = parseTimeout(value);
                continue;
            }
            if (arg.startsWith("--timeout=")) {
                if (!"compile".equals(action) && !"apply".equals(action) && !"wait".equals(action)) {
                    throw new UsageException("--timeout is only supported by compile/apply/wait");
                }
                options.timeoutMs = parseTimeout(arg.substring("--timeout=".length()));
                continue;
            }
            if ("--json".equals(arg)) {
                options.json = true;
                continue;
            }
            if ("--cwd".equals(arg)) {
                if (!"compile".equals(action) && !"apply".equals(action)) {
                    throw new UsageException("--cwd is only supported by compile/apply");
                }
                String value = requireOptionValue(args, i, "--cwd");
                i++;
                if (value.isBlank()) {
                    throw new UsageException("cwd must not be empty");
                }
                options.cwd = value;
                continue;
            }
            if (arg.startsWith("--cwd=")) {
                if (!"compile".equals(action) && !"apply".equals(action)) {
                    throw new UsageException("--cwd is only supported by compile/apply");
                }
                String value = arg.substring("--cwd=".length());
                if (value.isBlank()) {
                    throw new UsageException("cwd must not be empty");
                }
                options.cwd = value;
                continue;
            }
            if ("--args".equals(arg)) {
                if (!"invoke".equals(action)) {
                    throw new UsageException("--args is only supported by invoke");
                }
                options.argsJson = requireOptionValue(args, i, "--args");
                i++;
                continue;
            }
            if (arg.startsWith("--args=")) {
                if (!"invoke".equals(action)) {
                    throw new UsageException("--args is only supported by invoke");
                }
                options.argsJson = arg.substring("--args=".length());
                continue;
            }
            if ("--project".equals(arg)) {
                if (!"setup".equals(action)) {
                    throw new UsageException("--project is only supported by setup/install");
                }
                options.project = requireOptionValue(args, i, "--project").trim();
                if (options.project.isBlank()) {
                    throw new UsageException("project must not be empty");
                }
                i++;
                continue;
            }
            if (arg.startsWith("--project=")) {
                if (!"setup".equals(action)) {
                    throw new UsageException("--project is only supported by setup/install");
                }
                options.project = arg.substring("--project=".length()).trim();
                if (options.project.isBlank()) {
                    throw new UsageException("project must not be empty");
                }
                continue;
            }
            if ("--global".equals(arg)) {
                if (!"setup".equals(action)) {
                    throw new UsageException("--global is only supported by setup/install");
                }
                options.global = true;
                continue;
            }
            if ("--jar".equals(arg)) {
                if (!"setup".equals(action)) {
                    throw new UsageException("--jar is only supported by setup/install");
                }
                options.jar = requireOptionValue(args, i, "--jar").trim();
                i++;
                continue;
            }
            if (arg.startsWith("--jar=")) {
                if (!"setup".equals(action)) {
                    throw new UsageException("--jar is only supported by setup/install");
                }
                options.jar = arg.substring("--jar=".length()).trim();
                continue;
            }
            if (arg.startsWith("--")) {
                throw new UsageException("unknown option: " + arg);
            }
            options.positionals.add(arg);
        }
        if (options.clear && !"sql".equals(action)) {
            throw new UsageException("--clear is only supported by sql");
        }
        validatePositionals(action, options);
        return options;
    }

    private static void validatePositionals(String action, CliOptions options) {
        List<String> positionals = options.positionals;
        switch (action) {
            case "status", "trigger", "last-failure" -> {
                if (positionals.size() > 1) {
                    throw new UsageException("too many arguments");
                }
                if (positionals.size() == 1) {
                    if (options.sawPortOption || options.sawPortsOption) {
                        throw new UsageException("port specified more than once");
                    }
                    try {
                        options.optionPorts.add(parsePort(positionals.get(0)));
                    } catch (IllegalArgumentException e) {
                        throw new UsageException("invalid port: " + e.getMessage());
                    }
                }
            }
            case "push" -> {
                if (positionals.isEmpty()) {
                    throw new UsageException("missing required argument: <path>");
                }
                if (positionals.size() > 1) {
                    throw new UsageException("too many arguments");
                }
            }
            case "invoke" -> {
                if (positionals.size() < 2) {
                    throw new UsageException("missing required arguments: <className|@beanName> <method>");
                }
                if (positionals.get(0).isBlank()) {
                    throw new UsageException("invalid arguments: className or @beanName must not be empty");
                }
                if (positionals.get(1).isBlank()) {
                    throw new UsageException("invalid arguments: method must not be empty");
                }
                if ("@".equals(positionals.get(0).trim())) {
                    throw new UsageException("invalid arguments: bean name is required after '@'");
                }
                if (options.argsJson != null) {
                    if (positionals.size() > 3) {
                        throw new UsageException("too many arguments");
                    }
                    if (positionals.size() == 3) {
                        if (options.sawPortOption || options.sawPortsOption) {
                            throw new UsageException("port specified more than once");
                        }
                        try {
                            options.optionPorts.add(parsePort(positionals.get(2)));
                        } catch (IllegalArgumentException e) {
                            throw new UsageException("invalid port: " + e.getMessage());
                        }
                    }
                }
            }
            case "compile" -> {
                if (positionals.size() > 1) {
                    throw new UsageException("too many arguments");
                }
                if (positionals.size() == 1) {
                    if (options.sawPortOption || options.sawPortsOption) {
                        throw new UsageException("port specified more than once");
                    }
                    try {
                        options.optionPorts.add(parsePort(positionals.get(0)));
                    } catch (IllegalArgumentException e) {
                        throw new UsageException("invalid port: " + e.getMessage());
                    }
                }
            }
            case "apply", "wait" -> {
                if (positionals.size() > 1) {
                    throw new UsageException("too many arguments");
                }
                if (positionals.size() == 1) {
                    if (options.sawPortOption || options.sawPortsOption) {
                        throw new UsageException("port specified more than once");
                    }
                    try {
                        options.optionPorts.add(parsePort(positionals.get(0)));
                    } catch (IllegalArgumentException e) {
                        throw new UsageException("invalid port: " + e.getMessage());
                    }
                }
            }
            case "groovy" -> {
                if (positionals.isEmpty()) {
                    throw new UsageException("missing required argument: <script>");
                }
            }
            case "sql" -> {
                if (!positionals.isEmpty()) {
                    throw new UsageException("too many arguments");
                }
            }
            case "find-url" -> {
                if (positionals.isEmpty()) {
                    throw new UsageException("missing required argument: <url>");
                }
                if (positionals.size() > 2) {
                    throw new UsageException("too many arguments");
                }
            }
            case "list-methods" -> {
                if (positionals.isEmpty()) {
                    throw new UsageException("missing required argument: <className|beanName>");
                }
                if (positionals.size() > 1) {
                    throw new UsageException("too many arguments");
                }
            }
            case "setup" -> {
                if (!positionals.isEmpty()) {
                    throw new UsageException("too many arguments");
                }
            }
            default -> throw new UsageException("unknown command: " + action);
        }
    }

    private static String requireOptionValue(String[] args, int index, String option) {
        if (index + 1 >= args.length) {
            throw new UsageException("missing value for " + option);
        }
        return args[index + 1];
    }

    private static int parseOptionPort(String raw) {
        try {
            return parsePort(raw);
        } catch (IllegalArgumentException e) {
            throw new UsageException("invalid port: " + e.getMessage());
        }
    }

    private static List<Integer> parsePortList(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new UsageException("invalid port: port list is empty");
        }
        List<Integer> ports = new ArrayList<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                throw new UsageException("invalid port: empty port in list");
            }
            ports.add(parseOptionPort(trimmed));
        }
        return ports;
    }

    private static int execute(String action, CliOptions options, PrintStream out, PrintStream err,
                               BuildRunner buildRunner) {
        List<Integer> ports = options.resolvePorts();
        String token = options.token;
        return switch (action) {
            case "status", "trigger", "last-failure" -> callPorts(
                    ports,
                    pathOfLegacy(action),
                    port -> send(action, port, token),
                    out, err);
            case "push" -> executePush(options, ports, token, out, err);
            case "invoke" -> executeInvoke(options, ports, token, out, err);
            case "groovy" -> {
                String script = String.join(" ", options.positionals);
                yield callPorts(ports, "/groovy",
                        port -> groovy(script, port, token), out, err);
            }
            case "sql" -> callPorts(ports, options.clear ? "/sql/clear" : "/sql",
                    port -> sql(options.clear, port, token), out, err);
            case "find-url" -> executeFindUrl(options, out, err);
            case "list-methods" -> executeListMethods(options, ports, token, out, err);
            case "compile" -> options.wait
                    ? executeApply(options, ports, token, out, err, buildRunner)
                    : executeCompile(options, ports, token, out, err, buildRunner);
            case "apply" -> executeApply(options, ports, token, out, err, buildRunner);
            case "wait" -> executeWait(options, ports, token, out, err);
            case "setup" -> executeSetup(options, out, err);
            default -> {
                err.println("[hotreload-ctl] unknown command: " + action);
                yield 2;
            }
        };
    }

    private static int executeInvoke(CliOptions options, List<Integer> ports, String token,
                                     PrintStream out, PrintStream err) {
        String target = options.positionals.get(0);
        String method = options.positionals.get(1);
        List<?> args;
        if (options.argsJson != null) {
            Object parsed;
            try {
                parsed = Json.parse(options.argsJson);
            } catch (IllegalArgumentException e) {
                throw new UsageException("invalid --args JSON: " + e.getMessage());
            }
            if (!(parsed instanceof List<?> list)) {
                throw new UsageException("--args must be a JSON array");
            }
            args = list;
        } else {
            args = options.positionals.size() > 2
                    ? new ArrayList<>(options.positionals.subList(2, options.positionals.size()))
                    : List.of();
        }
        List<?> finalArgs = args;
        return callPorts(ports, "/invoke",
                port -> invoke(target, method, finalArgs, port, token), out, err);
    }

    /**
     * compile 子命令：执行构建命令（默认 {@code mvn -q -DskipTests compile}，可用 {@code -- <cmd...>} 覆盖），
     * 构建成功（退出码 0）后 POST /trigger 并拉取 /status 打印 JSON；构建失败或连接失败返回 1。
     */
    private static int executeCompile(CliOptions options, List<Integer> ports, String token,
                                      PrintStream out, PrintStream err, BuildRunner buildRunner) {
        List<String> command = buildCompileCommand(options.commandArgs);
        Path cwd = null;
        if (options.cwd != null) {
            cwd = Path.of(options.cwd).toAbsolutePath().normalize();
            if (!Files.isDirectory(cwd)) {
                err.println("[hotreload-ctl] working directory does not exist: " + cwd);
                return 1;
            }
        }
        int exitCode;
        try {
            exitCode = buildRunner.run(command, cwd, out, err);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("[hotreload-ctl] build command interrupted");
            return 1;
        } catch (IOException | RuntimeException e) {
            err.println("[hotreload-ctl] cannot run build command " + String.join(" ", command)
                    + ": " + describe(e));
            return 1;
        }
        if (exitCode != 0) {
            err.println("[hotreload-ctl] build command failed with exit code " + exitCode);
            return 1;
        }
        int triggerCode = callPorts(ports, "/trigger",
                port -> request("POST", "/trigger", port, null, token), DISCARD, err);
        if (triggerCode != 0) {
            return triggerCode;
        }
        return callPorts(ports, "/status",
                port -> request("GET", "/status", port, null, token), out, err);
    }

    /**
     * apply 子命令：执行构建命令（默认 {@code mvn -q -DskipTests compile}，可用 {@code -- <cmd...>} 覆盖），
     * 构建成功后触发 rescan 并等待重载完成，根据结果输出 apply_method 与退出码。
     */
    private static int executeApply(CliOptions options, List<Integer> ports, String token,
                                    PrintStream out, PrintStream err, BuildRunner buildRunner) {
        int port = ports.get(0);
        List<String> command = buildCompileCommand(options.commandArgs);
        Path cwd = null;
        if (options.cwd != null) {
            cwd = Path.of(options.cwd).toAbsolutePath().normalize();
            if (!Files.isDirectory(cwd)) {
                err.println("[hotreload-ctl] working directory does not exist: " + cwd);
                return 1;
            }
        }
        int buildCode;
        try {
            buildCode = buildRunner.run(command, cwd, DISCARD, err);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("[hotreload-ctl] build command interrupted");
            return 1;
        } catch (IOException | RuntimeException e) {
            err.println("[hotreload-ctl] cannot run build command " + String.join(" ", command)
                    + ": " + describe(e));
            return 1;
        }
        if (buildCode != 0) {
            err.println("[hotreload-ctl] build command failed with exit code " + buildCode);
            return 1;
        }
        ApplyResult result = awaitOneResult(port, token, options.timeoutMs, err);
        return emitApplyResult(result, out, err, options.json);
    }

    /**
     * wait 子命令：触发一次 rescan 并等待重载完成（不编译）。
     */
    private static int executeWait(CliOptions options, List<Integer> ports, String token,
                                   PrintStream out, PrintStream err) {
        int port = ports.get(0);
        ApplyResult result = awaitOneResult(port, token, options.timeoutMs, err);
        return emitApplyResult(result, out, err, options.json);
    }

    /**
     * setup/install 子命令：写入/合并官方 Skill 与 MCP 配置，幂等且不覆盖已有其它配置；
     * {@code --global} 时打印 Claude Code / Codex / Cursor 一键配置命令。不依赖联网。
     */
    private static int executeSetup(CliOptions options, PrintStream out, PrintStream err) {
        if (options.global) {
            return SkillInstaller.printGlobalCommands(options.jar, out, err);
        }
        Path project = options.project == null || options.project.isBlank()
                ? Path.of("").toAbsolutePath().normalize()
                : Path.of(options.project).toAbsolutePath().normalize();
        if (!Files.isDirectory(project)) {
            err.println("[hotreload-ctl] project directory does not exist: " + project);
            return 1;
        }
        String devJar = SkillInstaller.locateDevJar(options.jar);
        if (devJar == null) {
            err.println("[hotreload-ctl] cannot locate hotreload-dev jar; pass --jar <path> or build hotreload-dev first");
            return 1;
        }
        return SkillInstaller.install(project, devJar, out, err);
    }

    /**
     * 编译结果转 apply 流程：编译失败直接返回 compile-failed，否则触发 + 等待。
     */
    static ApplyResult finishApply(int buildCode, int port, String token, long timeoutMs) {
        if (buildCode != 0) {
            return new ApplyResult(1, "compile-failed", "apply_method=compile-failed",
                    "build exit code " + buildCode);
        }
        return awaitOneResult(port, token, timeoutMs, null);
    }

    /**
     * 对单个端口触发 rescan 并等待重载完成，解析 /await 响应判定 apply_method。
     * 先 GET /status 捕获当前 generation 作为基线（避免 flush 早于 await 到达导致漏等）。
     */
    static ApplyResult awaitOneResult(int port, String token, long timeoutMs, PrintStream err) {
        long baseGeneration = currentGeneration(port, token);
        ControlResponse trigger;
        try {
            trigger = request("POST", "/trigger", port, null, token);
        } catch (IOException | InterruptedException e) {
            return new ApplyResult(3, "timeout", "apply_method=timeout", "cannot connect to control endpoint: " + describe(e));
        }
        if (!trigger.ok()) {
            return new ApplyResult(3, "timeout", "apply_method=timeout",
                    "trigger HTTP " + trigger.statusCode() + ": " + trigger.body());
        }
        long generation = baseGeneration + 1;
        String body = "{\"generation\":" + generation + ",\"timeoutMs\":" + timeoutMs + "}";
        ControlResponse awaitResponse;
        try {
            awaitResponse = request("POST", "/await", port, body, token);
        } catch (IOException | InterruptedException e) {
            return new ApplyResult(3, "timeout", "apply_method=timeout", "cannot connect to control endpoint: " + describe(e));
        }
        if (!awaitResponse.ok()) {
            return new ApplyResult(3, "timeout", "apply_method=timeout",
                    "await HTTP " + awaitResponse.statusCode() + ": " + awaitResponse.body());
        }
        Map<String, Object> json;
        try {
            json = awaitObject(Json.parse(awaitResponse.body()));
        } catch (RuntimeException e) {
            return new ApplyResult(3, "timeout", "apply_method=timeout", "bad await response: " + awaitResponse.body());
        }
        boolean completed = boolValue(json, "completed");
        int applied = intValue(json, "applied");
        int skipped = intValue(json, "skipped");
        int rejected = intValue(json, "rejected");
        boolean restartRequested = boolValue(json, "restartRequested");
        String reason = stringValue(json, "reason");
        String method;
        if (!completed) {
            method = "timeout";
        } else if (restartRequested) {
            method = "fast-restart";
        } else if (rejected > 0) {
            method = "refused";
        } else if (applied > 0) {
            method = "hot-swap";
        } else {
            method = "no-change";
        }
        int code = "refused".equals(method) ? 2 : "timeout".equals(method) ? 3 : 0;
        String line = "apply_method=" + method + (reason == null || reason.isEmpty() ? "" : " reason=" + reason);
        return new ApplyResult(code, method, line, reason == null ? "" : reason);
    }

    /**
     * 输出 apply 结果：默认一行摘要，--json 时输出 JSON 对象；返回退出码。
     */
    private static int emitApplyResult(ApplyResult result, PrintStream out, PrintStream err, boolean json) {
        if (json) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("apply_method", result.applyMethod());
            payload.put("exit_code", result.exitCode());
            payload.put("summary", result.summaryLine());
            payload.put("reason", result.reason());
            out.println(Json.stringify(payload));
        } else {
            out.println(result.summaryLine());
        }
        return result.exitCode();
    }

    /**
     * 执行编译并等待重载完成（供 MCP 复用）：编译失败返回 compile-failed，否则触发 + 等待。
     */
    public static ApplyResult apply(List<String> buildCommand, Path cwd, int port, String token,
                                    long timeoutMs, PrintStream err) {
        if (buildCommand == null || buildCommand.isEmpty()) {
            buildCommand = DEFAULT_COMPILE_COMMAND;
        }
        int buildCode;
        try {
            buildCode = runBuildProcess(buildCommand, cwd, DISCARD, err);
        } catch (IOException | InterruptedException | RuntimeException e) {
            return new ApplyResult(1, "compile-failed", "apply_method=compile-failed",
                    "cannot run build: " + describe(e));
        }
        return finishApply(buildCode, port, token, timeoutMs);
    }

    /**
     * 触发一次 rescan 并等待重载完成（供 MCP 复用）。
     */
    public static ApplyResult wait(int port, String token, long timeoutMs) {
        return awaitOneResult(port, token, timeoutMs, null);
    }

    private static long parseTimeout(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new UsageException("timeout must not be empty");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new UsageException("invalid --timeout: " + raw);
        }
    }

    private static long currentGeneration(int port, String token) {
        try {
            ControlResponse status = request("GET", "/status", port, null, token);
            if (status.ok()) {
                Map<String, Object> json = awaitObject(Json.parse(status.body()));
                Object gen = json.get("generation");
                if (gen instanceof Number number) {
                    return number.longValue();
                }
            }
        } catch (IOException | InterruptedException | RuntimeException ignored) {
            // /status 不可用时基线为 0，退化为「等待下一次 flush」
        }
        return 0L;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> awaitObject(Object parsed) {
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new IllegalStateException("await response is not a JSON object: " + parsed);
        }
        return (Map<String, Object>) map;
    }

    private static boolean boolValue(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value instanceof Boolean bool && bool;
    }

    private static int intValue(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value instanceof Number number ? number.intValue() : 0;
    }

    private static String stringValue(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * 拼接 compile 构建命令：未提供自定义命令时返回默认 mvn 编译命令。
     */
    static List<String> buildCompileCommand(List<String> commandArgs) {
        if (commandArgs == null || commandArgs.isEmpty()) {
            return DEFAULT_COMPILE_COMMAND;
        }
        return List.copyOf(commandArgs);
    }

    /**
     * 默认构建执行器：ProcessBuilder 启动命令并合并捕获 stdout/stderr，捕获输出写入 err（保持 stdout 仅含 JSON）。
     */
    private static int runBuildProcess(List<String> command, Path workingDirectory,
                                       PrintStream out, PrintStream err)
            throws IOException, InterruptedException {
        List<String> effective = new ArrayList<>(command);
        if (isWindows() && !effective.isEmpty() && "mvn".equals(effective.get(0))) {
            // Windows 上 Maven 入口是 mvn.cmd，ProcessBuilder 不会自动按 PATHEXT 解析
            effective.set(0, "mvn.cmd");
        }
        ProcessBuilder builder = new ProcessBuilder(effective);
        if (workingDirectory != null) {
            builder.directory(workingDirectory.toFile());
        }
        builder.redirectErrorStream(true);
        Process process = builder.start();
        try (InputStream in = process.getInputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                err.write(buffer, 0, read);
            }
            err.flush();
        }
        return process.waitFor();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static int executePush(CliOptions options, List<Integer> ports, String token,
                                   PrintStream out, PrintStream err) {
        Path path = Path.of(options.positionals.get(0));
        String payload;
        try {
            payload = buildPushPayload(path);
        } catch (IOException | RuntimeException e) {
            err.println("[hotreload-ctl] cannot read push path " + path + ": " + describe(e));
            return 1;
        }
        return callPorts(ports, "/reload",
                port -> pushPayload(payload, port, token), out, err);
    }

    private static int executeFindUrl(CliOptions options, PrintStream out, PrintStream err) {
        String url = options.positionals.get(0);
        Path sourceDir;
        if (options.positionals.size() > 1) {
            sourceDir = Path.of(options.positionals.get(1));
        } else {
            sourceDir = HttpUrlLocator.defaultSourceDir();
        }
        try {
            List<HttpUrlLocator.Match> matches = HttpUrlLocator.find(sourceDir, url);
            if (matches.isEmpty()) {
                err.println("[hotreload-ctl] no controller method matches " + url
                        + " in " + sourceDir.toAbsolutePath().normalize());
                return 1;
            }
            for (HttpUrlLocator.Match match : matches) {
                out.println(HttpUrlLocator.format(match));
            }
            return 0;
        } catch (IOException | RuntimeException e) {
            err.println("[hotreload-ctl] cannot locate URL " + url + ": " + describe(e));
            return 1;
        }
    }

    private static int executeListMethods(CliOptions options, List<Integer> ports, String token,
                                           PrintStream out, PrintStream err) {
        String target = options.positionals.get(0);
        boolean isBean = target.startsWith("@");
        String bean = isBean ? target.substring(1).trim() : null;
        String className = isBean ? null : target;
        return callPorts(ports, "/list-methods",
                port -> listMethods(className, bean, port, token), out, err);
    }

    @FunctionalInterface
    private interface PortCall {
        ControlResponse call(int port) throws IOException, InterruptedException;
    }

    private static int callPorts(List<Integer> ports, String path, PortCall call,
                                 PrintStream out, PrintStream err) {
        boolean multiple = ports.size() > 1;
        boolean anyFailure = false;
        for (int port : ports) {
            try {
                ControlResponse response = call.call(port);
                if (response.ok()) {
                    if (multiple) {
                        out.println("[" + port + "] " + response.body());
                    } else {
                        out.println(response.body());
                    }
                } else {
                    anyFailure = true;
                    String prefix = multiple ? "port " + port + " " : "";
                    err.println("[hotreload-ctl] " + prefix + "control endpoint returned HTTP "
                            + response.statusCode() + ": " + response.body());
                }
            } catch (IOException e) {
                anyFailure = true;
                String prefix = multiple ? "port " + port + " " : "";
                err.println("[hotreload-ctl] " + prefix + "cannot connect to HotReload control endpoint "
                        + "http://" + HOST + ":" + port + path + ": " + describe(e));
                err.println("[hotreload-ctl] make sure the app was started with -D"
                        + PORT_CONFIG_KEY + "=" + port + " and the port is reachable on " + HOST);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                err.println("[hotreload-ctl] request interrupted");
                return 1;
            }
        }
        return anyFailure ? 1 : 0;
    }

    private static void printUsage(PrintStream stream) {
        stream.println("""
                Usage: hotreload-ctl <command> [options]

                Commands:
                  status [port]                         查询运行中 agent 的状态
                  trigger [port]                        触发一次监听根目录的全量 rescan
                  last-failure [port]                   查询最近一次热重载失败信息
                  push <path> [--port p|--ports p1,p2]  推送 .class / 资源文件或目录到运行中的 agent（/reload）
                  invoke <className|@beanName> <method> [arg...]
                  invoke <className|@beanName> <method> [port] --args '[...]'
                                                        调用指定类或 Spring bean 的方法（/invoke）
                  compile [port] [--cwd <dir>] [-- <build command...>]
                                                执行构建后触发 /trigger 并打印 /status JSON
                  apply [port] [--cwd <dir>] [--timeout <ms>] [--json] [-- <build command...>]
                                                编译 + 触发 + 等待重载完成，输出 apply_method 一行摘要
                  wait [port] [--timeout <ms>] [--json]
                                                触发 rescan 并等待重载完成，输出 apply_method
                  groovy <script>                       执行 Groovy 脚本（/groovy）
                  sql [--clear]                         查看 SQL 记录（/sql）或清理记录（/sql/clear）
                  find-url <url> [sourceDir]            在本地源码中定位匹配的 controller 方法与 file:line
                  list-methods <className|@beanName>     枚举类或 Spring bean 的方法签名（/list-methods）
                  setup|install [--project <dir>] [--jar <path>] [--global]
                                                写入/合并官方 Skill 与 MCP 配置（幂等，不联网）

                Options:
                  --port <port>        指定单个控制接口端口
                  --ports p1,p2,...    依次发送到多个控制接口端口（任一失败返回 1）
                  --token <token>      控制接口 token（也可用系统属性/环境变量 HOTRELOAD_CONTROL_TOKEN）
                  --clear              sql 命令：清理 SQL 记录
                  --cwd <dir>          compile/apply 命令：构建工作目录（默认当前目录）
                  --args <json>        invoke 命令：JSON 数组形式的参数（保留数字/布尔/null）
                  --wait               compile 命令：构建后等待重载完成（等价于 apply）
                  --timeout <ms>       apply/wait/compile --wait：等待重载完成的超时毫秒（默认 15000）
                  --json               apply/wait：以 JSON 对象输出结果（默认一行 apply_method=... 摘要）

                apply_method 语义：hot-swap（成功热替换）/ no-change（无需变更）/ fast-restart（触发快速重启）
                                  / refused（被拒绝需重启，退出码 2）/ timeout（超时或连接失败，退出码 3）

                Port resolution: [port] / --port > system property HOTRELOAD_CONTROL_PORT / hotreload.control-port
                                 > environment variable HOTRELOAD_CONTROL_PORT > default 17865""");
    }
}
