package lab.watt.hotreload.dev.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 JSON 解析与序列化：仅覆盖 MCP 行分隔 JSON-RPC 所需的 Map/List/String/Number/Boolean/null，
 * 不引入任何第三方依赖。解析失败抛出 IllegalArgumentException。
 */
public final class Json {

    private static final int MAX_DEPTH = 64;

    private final String text;
    private int pos;
    private int depth;

    private Json(String text) {
        this.text = text;
    }

    /**
     * 解析完整 JSON 文本；多余字符或语法错误抛出 IllegalArgumentException。
     */
    public static Object parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("input is null");
        }
        Json parser = new Json(text);
        parser.skipWhitespace();
        Object value = parser.parseValue();
        parser.skipWhitespace();
        if (parser.pos != text.length()) {
            throw new IllegalArgumentException("unexpected trailing characters at index " + parser.pos);
        }
        return value;
    }

    /**
     * 把 Map/List/String/Number/Boolean/null 序列化为单行 JSON 文本。
     */
    public static String stringify(Object value) {
        StringBuilder sb = new StringBuilder(128);
        write(value, sb);
        return sb.toString();
    }

    private Object parseValue() {
        int c = peek();
        if (c < 0) {
            throw error("unexpected end of input");
        }
        return switch (c) {
            case '{' -> parseObject();
            case '[' -> parseArray();
            case '"' -> parseString();
            case 't' -> parseLiteral("true", Boolean.TRUE);
            case 'f' -> parseLiteral("false", Boolean.FALSE);
            case 'n' -> parseLiteral("null", null);
            default -> {
                if (c == '-' || isDigit(c)) {
                    yield parseNumber();
                }
                throw error("unexpected character '" + (char) c + "' at index " + pos);
            }
        };
    }

    private Map<String, Object> parseObject() {
        enter();
        pos++; // '{'
        Map<String, Object> map = new LinkedHashMap<>();
        skipWhitespace();
        if (peek() == '}') {
            pos++;
            depth--;
            return map;
        }
        while (true) {
            skipWhitespace();
            if (peek() != '"') {
                throw error("expected object key string at index " + pos);
            }
            String key = parseString();
            skipWhitespace();
            if (peek() != ':') {
                throw error("expected ':' after key at index " + pos);
            }
            pos++;
            skipWhitespace();
            map.put(key, parseValue());
            skipWhitespace();
            int c = peek();
            if (c == ',') {
                pos++;
                continue;
            }
            if (c == '}') {
                pos++;
                depth--;
                return map;
            }
            throw error("expected ',' or '}' at index " + pos);
        }
    }

    private List<Object> parseArray() {
        enter();
        pos++; // '['
        List<Object> list = new ArrayList<>();
        skipWhitespace();
        if (peek() == ']') {
            pos++;
            depth--;
            return list;
        }
        while (true) {
            skipWhitespace();
            list.add(parseValue());
            skipWhitespace();
            int c = peek();
            if (c == ',') {
                pos++;
                continue;
            }
            if (c == ']') {
                pos++;
                depth--;
                return list;
            }
            throw error("expected ',' or ']' at index " + pos);
        }
    }

    private String parseString() {
        pos++; // opening quote
        StringBuilder sb = new StringBuilder();
        while (true) {
            int c = peek();
            if (c < 0) {
                throw error("unterminated string");
            }
            pos++;
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\') {
                int esc = peek();
                if (esc < 0) {
                    throw error("unterminated escape");
                }
                pos++;
                switch (esc) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> sb.append(parseUnicode());
                    default -> throw error("invalid escape \\" + (char) esc);
                }
            } else if (c < 0x20) {
                throw error("unescaped control character in string");
            } else {
                sb.append((char) c);
            }
        }
    }

    private char parseUnicode() {
        if (pos + 4 > text.length()) {
            throw error("incomplete unicode escape");
        }
        String hex = text.substring(pos, pos + 4);
        pos += 4;
        try {
            return (char) Integer.parseInt(hex, 16);
        } catch (NumberFormatException e) {
            throw error("invalid unicode escape \\u" + hex);
        }
    }

    private Number parseNumber() {
        int start = pos;
        if (peek() == '-') {
            pos++;
        }
        int intStart = pos;
        while (isDigit(peek())) {
            pos++;
        }
        if (pos == intStart) {
            throw error("invalid number at index " + start);
        }
        boolean floating = false;
        if (peek() == '.') {
            floating = true;
            pos++;
            int fracStart = pos;
            while (isDigit(peek())) {
                pos++;
            }
            if (pos == fracStart) {
                throw error("invalid number fraction at index " + start);
            }
        }
        if (peek() == 'e' || peek() == 'E') {
            floating = true;
            pos++;
            if (peek() == '+' || peek() == '-') {
                pos++;
            }
            int expStart = pos;
            while (isDigit(peek())) {
                pos++;
            }
            if (pos == expStart) {
                throw error("invalid number exponent at index " + start);
            }
        }
        String raw = text.substring(start, pos);
        try {
            if (floating) {
                double value = Double.parseDouble(raw);
                if (!Double.isFinite(value)) {
                    throw error("non-finite number at index " + start);
                }
                return value;
            }
            try {
                return Long.parseLong(raw);
            } catch (NumberFormatException e) {
                double value = Double.parseDouble(raw);
                if (!Double.isFinite(value)) {
                    throw error("non-finite number at index " + start);
                }
                return value;
            }
        } catch (NumberFormatException e) {
            throw error("invalid number '" + raw + "'");
        }
    }

    private Object parseLiteral(String literal, Object value) {
        if (!text.startsWith(literal, pos)) {
            throw error("invalid literal at index " + pos);
        }
        pos += literal.length();
        return value;
    }

    private int peek() {
        return pos < text.length() ? text.charAt(pos) : -1;
    }

    private void skipWhitespace() {
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                pos++;
            } else {
                break;
            }
        }
    }

    private void enter() {
        if (++depth > MAX_DEPTH) {
            throw error("json nesting too deep");
        }
    }

    private IllegalArgumentException error(String message) {
        return new IllegalArgumentException(message);
    }

    private static boolean isDigit(int c) {
        return c >= '0' && c <= '9';
    }

    private static void write(Object value, StringBuilder sb) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String text) {
            writeString(text, sb);
        } else if (value instanceof Boolean bool) {
            sb.append(bool.booleanValue());
        } else if (value instanceof Double || value instanceof Float) {
            double number = ((Number) value).doubleValue();
            if (Double.isFinite(number)) {
                sb.append(value);
            } else {
                sb.append("null");
            }
        } else if (value instanceof Number number) {
            sb.append(number);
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
                write(entry.getValue(), sb);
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
                write(item, sb);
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
