package lab.watt.hotreload.dev;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 本地源码 URL 定位器：扫描 {@code *.java} 文本，识别 Spring MVC 映射注解
 * （{@code @RequestMapping} / {@code @GetMapping} / {@code @PostMapping} / {@code @PutMapping} /
 * {@code @DeleteMapping} / {@code @PatchMapping}）与类级 {@code @RequestMapping} 前缀，
 * 并额外支持 JAX-RS {@code @Path} + {@code @GET}/{@code @POST}/{@code @PUT}/{@code @DELETE}。
 * 支持 {@code {id}} 路径变量按段匹配，忽略 query 参数；不依赖完整 Java parser。
 */
public final class HttpUrlLocator {

    private static final String DEFAULT_SOURCE_DIR = "src/main/java";
    private static final Pattern TYPE_DECL = Pattern.compile("\\b(?:class|interface|record|enum)\\s+([A-Za-z_$][\\w$]*)");
    private static final Pattern METHOD_NAME = Pattern.compile("\\b([A-Za-z_$][\\w$]*)\\s*\\(");

    private HttpUrlLocator() {
    }

    /** 匹配到的 controller 方法。 */
    public record Match(Path file, int line, String className, String methodName, String path) {
    }

    /** 默认源码目录：优先 src/main/java，不存在时回退到当前目录。 */
    public static Path defaultSourceDir() {
        Path preferred = Path.of(DEFAULT_SOURCE_DIR);
        if (Files.isDirectory(preferred)) {
            return preferred;
        }
        return Path.of(".").toAbsolutePath().normalize();
    }

    /** 格式化匹配结果为 {@code path -> File.java:line ClassName#method}。 */
    public static String format(Match match) {
        String fileName = match.file() == null ? "?" : match.file().getFileName().toString();
        return match.path() + " -> " + fileName + ":" + match.line() + " "
                + match.className() + "#" + match.methodName();
    }

    /**
     * 在 sourceDir 下递归扫描 Java 源码，返回 URL 匹配的 controller 方法；目录不存在时抛出 IOException。
     */
    public static List<Match> find(Path sourceDir, String url) throws IOException {
        if (sourceDir == null) {
            throw new IOException("source directory is required");
        }
        Path dir = sourceDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) {
            throw new IOException("source directory not found: " + sourceDir);
        }
        String requestPath = normalizeRequestPath(url);
        List<Path> javaFiles = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".java"))
                    .sorted(Comparator.comparing(Path::toString))
                    .forEach(javaFiles::add);
        }
        List<Match> matches = new ArrayList<>();
        for (Path file : javaFiles) {
            String source;
            try {
                source = Files.readString(file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                try {
                    source = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                } catch (IOException ignored) {
                    continue;
                }
            }
            matches.addAll(scanFile(file, source, requestPath));
        }
        matches.sort(Comparator.comparing((Match m) -> m.file().toString())
                .thenComparingInt(Match::line)
                .thenComparing(Match::path)
                .thenComparing(Match::methodName));
        return List.copyOf(matches);
    }

    private static List<Match> scanFile(Path file, String source, String requestPath) {
        SourceText stripped = stripComments(source);
        String code = stripped.code();
        String raw = stripped.raw();
        int[] depth = braceDepth(code);
        List<Annotation> annotations = findAnnotations(code, raw);

        int classKeywordPos = -1;
        String className = null;
        int classOpenBrace = -1;
        int classCloseBrace = code.length();
        Matcher typeMatcher = TYPE_DECL.matcher(code);
        while (typeMatcher.find()) {
            if (depth[typeMatcher.start()] != 0) {
                continue;
            }
            classKeywordPos = typeMatcher.start();
            className = typeMatcher.group(1);
            for (int p = typeMatcher.end(); p < code.length(); p++) {
                char c = code.charAt(p);
                if (c == '{') {
                    classOpenBrace = p;
                    break;
                }
                if (c == ';') {
                    break;
                }
            }
            if (classOpenBrace >= 0) {
                int d = 0;
                for (int p = classOpenBrace; p < code.length(); p++) {
                    char c = code.charAt(p);
                    if (c == '{') {
                        d++;
                    } else if (c == '}') {
                        d--;
                        if (d == 0) {
                            classCloseBrace = p;
                            break;
                        }
                    }
                }
            }
            break;
        }
        if (className == null || classOpenBrace < 0) {
            return List.of();
        }

        List<String> springPrefixes = new ArrayList<>();
        List<String> jaxrsPrefixes = new ArrayList<>();
        for (Annotation a : annotations) {
            if (a.start() >= classKeywordPos) {
                continue;
            }
            if (depth[a.start()] != 0) {
                continue;
            }
            if ("RequestMapping".equals(a.name())) {
                springPrefixes.addAll(extractPaths(a.args()));
            } else if ("Path".equals(a.name())) {
                jaxrsPrefixes.addAll(extractPaths(a.args()));
            }
        }
        if (springPrefixes.isEmpty()) {
            springPrefixes.add("");
        }
        if (jaxrsPrefixes.isEmpty()) {
            jaxrsPrefixes.add("");
        }

        Map<Integer, MethodInfo> methods = new LinkedHashMap<>();
        for (Annotation a : annotations) {
            if (!isRelevant(a.name())) {
                continue;
            }
            if (a.start() <= classOpenBrace || a.start() >= classCloseBrace) {
                continue;
            }
            if (depth[a.start()] != 1) {
                continue;
            }
            MethodDecl decl = findNextMethod(code, raw, a.end(), classCloseBrace);
            if (decl == null) {
                continue;
            }
            MethodInfo info = methods.computeIfAbsent(decl.namePos(), key -> new MethodInfo(decl));
            info.annotations().add(a);
        }

        List<Match> matches = new ArrayList<>();
        for (MethodInfo info : methods.values()) {
            boolean hasJaxrsVerb = false;
            boolean hasJaxrsPath = false;
            List<String> jaxrsMethodPaths = new ArrayList<>();
            for (Annotation a : info.annotations()) {
                if (isSpringMapping(a.name())) {
                    for (String combined : joinPaths(springPrefixes, extractPaths(a.args()))) {
                        if (matchesPath(combined, requestPath)) {
                            matches.add(new Match(file, info.decl().line(), className,
                                    info.decl().name(), combined));
                        }
                    }
                } else if (isJaxrsVerb(a.name())) {
                    hasJaxrsVerb = true;
                } else if ("Path".equals(a.name())) {
                    hasJaxrsPath = true;
                    jaxrsMethodPaths.addAll(extractPaths(a.args()));
                }
            }
            if (hasJaxrsVerb) {
                List<String> methodPaths = hasJaxrsPath && !jaxrsMethodPaths.isEmpty()
                        ? jaxrsMethodPaths : List.of("");
                for (String combined : joinPaths(jaxrsPrefixes, methodPaths)) {
                    if (matchesPath(combined, requestPath)) {
                        matches.add(new Match(file, info.decl().line(), className,
                                info.decl().name(), combined));
                    }
                }
            }
        }
        return matches;
    }

    private static boolean isRelevant(String name) {
        return isSpringMapping(name) || isJaxrsVerb(name) || "Path".equals(name);
    }

    private static boolean isSpringMapping(String name) {
        return switch (name) {
            case "RequestMapping", "GetMapping", "PostMapping", "PutMapping", "DeleteMapping",
                 "PatchMapping" -> true;
            default -> false;
        };
    }

    private static boolean isJaxrsVerb(String name) {
        return switch (name) {
            case "GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS" -> true;
            default -> false;
        };
    }

    private record MethodDecl(String name, int namePos, int line) {
    }

    private record Annotation(String name, String args, int start, int end, int line) {
    }

    private record MethodInfo(MethodDecl decl, List<Annotation> annotations) {
        MethodInfo(MethodDecl decl) {
            this(decl, new ArrayList<>());
        }
    }

    private record SourceText(String code, String raw) {
    }

    /** 去除注释（保留换行与位置），并在 code 副本中屏蔽字符串/字符字面量内容。 */
    private static SourceText stripComments(String source) {
        int n = source.length();
        char[] code = source.toCharArray();
        char[] raw = source.toCharArray();
        int i = 0;
        while (i < n) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
                int j = i;
                while (j < n && source.charAt(j) != '\n') {
                    if (source.charAt(j) != '\r') {
                        code[j] = ' ';
                        raw[j] = ' ';
                    }
                    j++;
                }
                i = j;
                continue;
            }
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '*') {
                int j = i;
                j += 2;
                while (j < n && !(source.charAt(j) == '*' && j + 1 < n && source.charAt(j + 1) == '/')) {
                    if (source.charAt(j) != '\n' && source.charAt(j) != '\r') {
                        code[j] = ' ';
                        raw[j] = ' ';
                    }
                    j++;
                }
                if (j < n) {
                    code[j] = ' ';
                    raw[j] = ' ';
                    j++;
                }
                if (j < n) {
                    code[j] = ' ';
                    raw[j] = ' ';
                    j++;
                }
                i = j;
                continue;
            }
            if (c == '"' && i + 2 < n && source.charAt(i + 1) == '"' && source.charAt(i + 2) == '"') {
                int j = i + 3;
                while (j < n) {
                    if (source.charAt(j) == '\\' && j + 1 < n) {
                        mask(code, j);
                        mask(code, j + 1);
                        j += 2;
                        continue;
                    }
                    if (source.charAt(j) == '"' && j + 2 < n
                            && source.charAt(j + 1) == '"' && source.charAt(j + 2) == '"') {
                        mask(code, j);
                        mask(code, j + 1);
                        mask(code, j + 2);
                        j += 3;
                        break;
                    }
                    mask(code, j);
                    j++;
                }
                for (int k = i; k < Math.min(j, n); k++) {
                    mask(code, k);
                }
                i = j;
                continue;
            }
            if (c == '"' || c == '\'') {
                char quote = c;
                mask(code, i);
                int j = i + 1;
                while (j < n) {
                    char d = source.charAt(j);
                    if (d == '\\' && j + 1 < n) {
                        mask(code, j);
                        mask(code, j + 1);
                        j += 2;
                        continue;
                    }
                    mask(code, j);
                    j++;
                    if (d == quote) {
                        break;
                    }
                    if (d == '\n') {
                        break;
                    }
                }
                i = j;
                continue;
            }
            i++;
        }
        return new SourceText(new String(code), new String(raw));
    }

    private static void mask(char[] code, int index) {
        if (index >= 0 && index < code.length) {
            char c = code[index];
            if (c != '\n' && c != '\r') {
                code[index] = ' ';
            }
        }
    }

    private static int[] braceDepth(String code) {
        int[] depth = new int[code.length()];
        int d = 0;
        for (int i = 0; i < code.length(); i++) {
            depth[i] = d;
            char c = code.charAt(i);
            if (c == '{') {
                d++;
            } else if (c == '}') {
                if (d > 0) {
                    d--;
                }
            }
        }
        return depth;
    }

    private static List<Annotation> findAnnotations(String code, String raw) {
        List<Annotation> result = new ArrayList<>();
        int n = code.length();
        for (int i = 0; i < n; i++) {
            if (code.charAt(i) != '@') {
                continue;
            }
            int j = i + 1;
            while (j < n && Character.isWhitespace(code.charAt(j))) {
                j++;
            }
            int nameStart = j;
            while (j < n && (Character.isJavaIdentifierPart(code.charAt(j)) || code.charAt(j) == '.')) {
                j++;
            }
            if (j == nameStart) {
                continue;
            }
            String fullName = code.substring(nameStart, j);
            String simple = fullName.contains(".")
                    ? fullName.substring(fullName.lastIndexOf('.') + 1) : fullName;
            int k = j;
            while (k < n && Character.isWhitespace(code.charAt(k))) {
                k++;
            }
            String args = "";
            int end = j;
            if (k < n && code.charAt(k) == '(') {
                int close = findMatchingParen(code, k);
                if (close > k) {
                    args = raw.substring(k + 1, close);
                    end = close + 1;
                } else {
                    end = k;
                }
            }
            result.add(new Annotation(simple, args, i, end, lineAt(raw, i)));
            i = Math.max(i, end - 1);
        }
        return result;
    }

    private static int findMatchingParen(String code, int open) {
        int depth = 0;
        for (int i = open; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int lineAt(String text, int pos) {
        int line = 1;
        int limit = Math.min(pos, text.length());
        for (int i = 0; i < limit; i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    private static MethodDecl findNextMethod(String code, String raw, int from, int classClose) {
        int n = Math.min(classClose, code.length());
        int p = from;
        while (p < n) {
            while (p < n && Character.isWhitespace(code.charAt(p))) {
                p++;
            }
            if (p < n && code.charAt(p) == '@') {
                p++;
                while (p < n && (Character.isJavaIdentifierPart(code.charAt(p)) || code.charAt(p) == '.')) {
                    p++;
                }
                int q = p;
                while (q < n && Character.isWhitespace(code.charAt(q))) {
                    q++;
                }
                if (q < n && code.charAt(q) == '(') {
                    int close = findMatchingParen(code, q);
                    p = close > q ? close + 1 : q + 1;
                }
                continue;
            }
            break;
        }
        if (p >= n) {
            return null;
        }
        Matcher matcher = METHOD_NAME.matcher(code);
        matcher.region(p, n);
        if (!matcher.find()) {
            return null;
        }
        String between = code.substring(p, matcher.start());
        if (between.indexOf(';') >= 0 || between.indexOf('{') >= 0
                || between.indexOf('}') >= 0 || between.indexOf('=') >= 0) {
            return null;
        }
        String name = matcher.group(1);
        if (isControlKeyword(name) || "new".equals(name)) {
            return null;
        }
        int declStart = p;
        while (declStart < n && Character.isWhitespace(code.charAt(declStart))) {
            declStart++;
        }
        return new MethodDecl(name, matcher.start(1), lineAt(raw, declStart));
    }

    private static boolean isControlKeyword(String name) {
        return switch (name) {
            case "if", "else", "for", "while", "do", "switch", "case", "catch", "try", "finally",
                 "return", "throw", "synchronized", "assert" -> true;
            default -> false;
        };
    }

    private static List<String> extractPaths(String args) {
        if (args == null || args.isBlank()) {
            return List.of("");
        }
        String valueExpr = null;
        for (String part : splitTopLevel(args, ',')) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eq = indexOfTopLevel(trimmed, '=');
            if (eq >= 0) {
                String key = trimmed.substring(0, eq).trim();
                if ("value".equals(key) || "path".equals(key)) {
                    valueExpr = trimmed.substring(eq + 1).trim();
                }
            } else if (valueExpr == null) {
                valueExpr = trimmed;
            }
        }
        if (valueExpr == null) {
            return List.of("");
        }
        List<String> literals = stringLiterals(valueExpr);
        if (literals.isEmpty()) {
            return List.of("");
        }
        String trimmedExpr = valueExpr.trim();
        if (trimmedExpr.startsWith("{") && trimmedExpr.endsWith("}")) {
            return literals;
        }
        if (literals.size() > 1) {
            return List.of(String.join("", literals));
        }
        return List.of(literals.get(0));
    }

    private static List<String> splitTopLevel(String text, char delimiter) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        int paren = 0;
        int brace = 0;
        boolean inString = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\' && i + 1 < text.length()) {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '(') {
                paren++;
            } else if (c == ')') {
                if (paren > 0) {
                    paren--;
                }
            } else if (c == '{') {
                brace++;
            } else if (c == '}') {
                if (brace > 0) {
                    brace--;
                }
            } else if (c == delimiter && paren == 0 && brace == 0) {
                parts.add(text.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(text.substring(start));
        return parts;
    }

    private static int indexOfTopLevel(String text, char target) {
        int paren = 0;
        int brace = 0;
        boolean inString = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\' && i + 1 < text.length()) {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '(') {
                paren++;
            } else if (c == ')') {
                if (paren > 0) {
                    paren--;
                }
            } else if (c == '{') {
                brace++;
            } else if (c == '}') {
                if (brace > 0) {
                    brace--;
                }
            } else if (c == target && paren == 0 && brace == 0) {
                return i;
            }
        }
        return -1;
    }

    private static List<String> stringLiterals(String text) {
        List<String> result = new ArrayList<>();
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c != '"') {
                i++;
                continue;
            }
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < n) {
                char d = text.charAt(i);
                i++;
                if (d == '"') {
                    break;
                }
                if (d == '\\' && i < n) {
                    char esc = text.charAt(i);
                    i++;
                    switch (esc) {
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'u' -> {
                            if (i + 4 <= n) {
                                try {
                                    sb.append((char) Integer.parseInt(text.substring(i, i + 4), 16));
                                    i += 4;
                                } catch (NumberFormatException e) {
                                    sb.append("\\u");
                                }
                            }
                        }
                        default -> sb.append(esc);
                    }
                } else {
                    sb.append(d);
                }
            }
            result.add(sb.toString());
        }
        return result;
    }

    private static List<String> joinPaths(List<String> prefixes, List<String> paths) {
        List<String> combined = new ArrayList<>();
        for (String prefix : prefixes) {
            for (String path : paths) {
                combined.add(joinPath(prefix, path));
            }
        }
        return combined;
    }

    private static String joinPath(String prefix, String path) {
        String p = prefix == null ? "" : prefix.trim();
        String m = path == null ? "" : path.trim();
        String joined;
        if (p.isEmpty()) {
            joined = m;
        } else if (m.isEmpty()) {
            joined = p;
        } else {
            String a = p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
            String b = m.startsWith("/") ? m : "/" + m;
            joined = a + b;
        }
        return normalizePath(joined);
    }

    private static String normalizePath(String raw) {
        if (raw == null) {
            return "/";
        }
        String path = raw.trim();
        if (path.isEmpty()) {
            return "/";
        }
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        int hash = path.indexOf('#');
        if (hash >= 0) {
            path = path.substring(0, hash);
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        path = path.replaceAll("/{2,}", "/");
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path;
    }

    private static String normalizeRequestPath(String rawUrl) {
        if (rawUrl == null) {
            return "/";
        }
        String value = rawUrl.trim();
        if (value.isEmpty()) {
            return "/";
        }
        if (value.contains("://")) {
            try {
                URI uri = URI.create(value);
                String path = uri.getPath();
                if (path != null && !path.isEmpty()) {
                    value = path;
                }
            } catch (RuntimeException ignored) {
                // 非法 URI：按普通路径处理
            }
        }
        return normalizePath(value);
    }

    private static boolean matchesPath(String pattern, String requestPath) {
        if (pattern.equals(requestPath)) {
            return true;
        }
        if (pattern.endsWith("/**")) {
            String base = pattern.substring(0, pattern.length() - 3);
            if (base.isEmpty()) {
                return true;
            }
            return requestPath.equals(base) || requestPath.startsWith(base + "/");
        }
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); ) {
            char c = pattern.charAt(i);
            if (c == '{') {
                int close = pattern.indexOf('}', i + 1);
                if (close > i) {
                    regex.append("[^/]+");
                    i = close + 1;
                    continue;
                }
            }
            if (c == '*') {
                if (i + 1 < pattern.length() && pattern.charAt(i + 1) == '*') {
                    regex.append(".*");
                    i += 2;
                } else {
                    regex.append("[^/]*");
                    i++;
                }
                continue;
            }
            regex.append(Pattern.quote(String.valueOf(c)));
            i++;
        }
        regex.append('$');
        return requestPath.matches(regex.toString());
    }
}
