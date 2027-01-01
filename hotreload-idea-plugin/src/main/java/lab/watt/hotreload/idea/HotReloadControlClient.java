package lab.watt.hotreload.idea;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * IDEA 插件侧控制接口 HTTP 客户端：与运行中 agent 的 {@code /invoke}、{@code /list-methods}、{@code /status}
 * 等端点通信，供方法调用面板与设置页使用。仅绑定 127.0.0.1，支持可选 token 鉴权。
 */
final class HotReloadControlClient {

    private static final Logger LOG = Logger.getInstance(HotReloadControlClient.class);

    static final int DEFAULT_PORT = 17865;
    static final String TOKEN_HEADER = "X-HotReload-Token";
    static final String HOST = "127.0.0.1";

    private HotReloadControlClient() {
    }

    /**
     * 发送 HTTP 请求并返回响应文本；连接失败返回 null。
     *
     * @param port    控制接口端口
     * @param token   控制令牌（可为 null）
     * @param method  HTTP 方法（GET / POST）
     * @param path    路径（如 /invoke、/list-methods）
     * @param body    POST 请求体 JSON（GET 时传 null）
     */
    static String request(int port, String token, String method, String path, String body) {
        try {
            URL url = URI.create("http://" + HOST + ":" + port + path).toURL();
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(10000);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Accept", "application/json");
            if (token != null && !token.isBlank()) {
                conn.setRequestProperty(TOKEN_HEADER, token);
            }
            if (body != null) {
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setDoOutput(true);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            String response = readStream(stream);
            conn.disconnect();
            return response;
        } catch (IOException e) {
            LOG.debug("HotReload control request failed: " + e);
            return null;
        }
    }

    /**
     * POST /invoke：调用指定类或 bean 的方法，返回 JSON 响应文本；失败返回 null。
     */
    static String invoke(int port, String token, String className, String bean, String methodName,
                         List<String> args) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (className != null && !className.isBlank()) {
            payload.put("className", className.trim());
        }
        if (bean != null && !bean.isBlank()) {
            payload.put("bean", bean.trim());
        }
        payload.put("method", methodName.trim());
        payload.put("args", args == null ? List.of() : args);
        String body = toJson(payload);
        return request(port, token, "POST", "/invoke", body);
    }

    /**
     * GET /list-methods：枚举类或 bean 的方法签名，返回 JSON 响应文本；失败返回 null。
     */
    static String listMethods(int port, String token, String className, String bean) {
        StringBuilder path = new StringBuilder("/list-methods?");
        if (className != null && !className.isBlank()) {
            path.append("className=").append(urlEncode(className.trim()));
        }
        if (bean != null && !bean.isBlank()) {
            if (path.length() > "/list-methods?".length()) {
                path.append("&");
            }
            path.append("bean=").append(urlEncode(bean.trim()));
        }
        return request(port, token, "GET", path.toString(), null);
    }

    /**
     * GET /status：查询 agent 状态，返回 JSON 响应文本；失败返回 null。
     */
    static String status(int port, String token) {
        return request(port, token, "GET", "/status", null);
    }

    /**
     * 解析控制接口端口：优先项目设置，其次默认 17865。
     */
    static int resolvePort(Project project) {
        try {
            HotReloadSettings settings = HotReloadSettings.getInstance();
            if (settings != null && settings.getControlPort() > 0) {
                return settings.getControlPort();
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return DEFAULT_PORT;
    }

    /**
     * 解析控制令牌：优先项目设置，其次系统属性 / 环境变量。
     */
    static String resolveToken(Project project) {
        try {
            HotReloadSettings settings = HotReloadSettings.getInstance();
            if (settings != null && settings.getControlToken() != null && !settings.getControlToken().isBlank()) {
                return settings.getControlToken();
            }
        } catch (Throwable ignored) {
            // ignore
        }
        String prop = System.getProperty("HOTRELOAD_CONTROL_TOKEN");
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        String env = System.getenv("HOTRELOAD_CONTROL_TOKEN");
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        return null;
    }

    private static String readStream(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = stream.read(buffer)) >= 0) {
            out.write(buffer, 0, read);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String urlEncode(String text) {
        try {
            return java.net.URLEncoder.encode(text, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return text;
        }
    }

    /**
     * 轻量 JSON 序列化（对象 → LinkedHashMap 序列化为 JSON 字符串）。
     */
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
        } else if (value instanceof List<?> list) {
            sb.append('[');
            boolean first = true;
            for (Object item : list) {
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
