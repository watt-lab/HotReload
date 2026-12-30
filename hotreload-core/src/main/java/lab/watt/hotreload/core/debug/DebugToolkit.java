package lab.watt.hotreload.core.debug;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 调试工具链核心实现：控制接口 {@code POST /invoke}、{@code POST /groovy} 的反射逻辑，以及轻量 JSON 解析。
 *
 * <p>不依赖任何第三方 JSON / 表达式库：Groovy 与 Spring 插件均通过类存在守卫 + 反射访问，
 * 缺失时返回明确错误（Groovy 缺失 → 501；Spring 缺失 → 404），方便单测用自定义 ClassLoader stub。</p>
 */
public final class DebugToolkit {

    private static final String GROOVY_SHELL = "groovy.lang.GroovyShell";
    private static final String SPRING_CONTEXT_REGISTRY = "lab.watt.hotreload.plugin.spring.SpringContextRegistry";

    private DebugToolkit() {
    }

    /**
     * 方法调用结果。
     *
     * @param result     返回值字符串表示；null 表示方法返回 null
     * @param resultType 返回值类型类名；null 表示返回 null
     * @param elapsedMs  耗时（毫秒）
     */
    public record InvokeResult(String result, String resultType, long elapsedMs) {
    }

    /**
     * 调试工具链异常：携带对应 HTTP 状态码（400 / 404 / 500 / 501）。
     */
    public static final class DebugException extends Exception {

        private static final long serialVersionUID = 1L;

        private final int status;

        public DebugException(int status, String message) {
            super(message);
            this.status = status;
        }

        public DebugException(int status, String message, Throwable cause) {
            super(message, cause);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    /**
     * 反射调用方法。
     *
     * @param className 目标类名（className 模式，可省略）
     * @param beanName  Spring bean 名（bean 模式，可省略；与 className 二选一）
     * @param method    方法名
     * @param args      字符串形式参数（可缺省为无参）
     */
    public static InvokeResult invoke(String className, String beanName, String method, List<String> args)
            throws DebugException {
        if (method == null || method.isBlank()) {
            throw new DebugException(400, "method is required");
        }
        String methodName = method.trim();
        List<String> effectiveArgs = args == null ? List.of() : args;
        boolean beanMode = beanName != null && !beanName.isBlank();
        boolean classMode = className != null && !className.isBlank();
        if (!beanMode && !classMode) {
            throw new DebugException(400, "className or bean is required");
        }

        long start = System.nanoTime();
        Class<?> type;
        Object target;
        if (beanMode) {
            target = resolveBean(beanName.trim());
            type = target.getClass();
        } else {
            Class<?> clazz = loadClassOrThrow(className.trim());
            type = clazz;
            target = null;
        }
        Resolved resolved = resolveMethod(type, methodName, effectiveArgs);
        if (!beanMode) {
            if (Modifier.isStatic(resolved.method.getModifiers())) {
                target = null;
            } else {
                target = instantiate(type);
            }
        }

        Object result;
        try {
            result = resolved.method.invoke(target, resolved.args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new DebugException(500, "method " + methodName + " threw "
                    + cause.getClass().getName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage()), cause);
        } catch (IllegalAccessException | IllegalArgumentException e) {
            throw new DebugException(500, "cannot invoke " + methodName + ": " + e);
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        if (result == null) {
            return new InvokeResult(null, null, elapsedMs);
        }
        return new InvokeResult(String.valueOf(result), result.getClass().getName(), elapsedMs);
    }

    /**
     * 用 GroovyShell 执行脚本并返回结果字符串（null → null）。
     *
     * @throws DebugException 400 空脚本；501 缺少 Groovy；500 脚本执行失败
     */
    public static String evaluateGroovy(String script) throws DebugException {
        if (script == null || script.isBlank()) {
            throw new DebugException(400, "script is required");
        }
        Class<?> shellClass;
        try {
            shellClass = loadClass(GROOVY_SHELL);
        } catch (ClassNotFoundException e) {
            throw new DebugException(501, "Groovy is not on the classpath: " + e.getMessage(), e);
        }
        try {
            Constructor<?> constructor = shellClass.getDeclaredConstructor();
            constructor.setAccessible(true);
            Object shell = constructor.newInstance();
            Method evaluate = shellClass.getMethod("evaluate", String.class);
            Object result = evaluate.invoke(shell, script);
            return result == null ? null : String.valueOf(result);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new DebugException(500, "groovy script failed: "
                    + cause.getClass().getName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage()), cause);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new DebugException(500, "groovy evaluation failed: " + e, e);
        }
    }

    /**
     * 解析 JSON 文本（对象 → LinkedHashMap，数组 → ArrayList，整数 → Long，小数 → Double）。
     */
    public static Object parseJson(String json) throws DebugException {
        if (json == null || json.isBlank()) {
            throw new DebugException(400, "request body is empty");
        }
        JsonParser parser = new JsonParser(json);
        try {
            Object value = parser.parseValue();
            parser.skipWhitespace();
            if (!parser.atEnd()) {
                throw new IllegalArgumentException("unexpected trailing content at position " + parser.pos);
            }
            return value;
        } catch (IllegalArgumentException e) {
            throw new DebugException(400, "invalid JSON: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 类加载与 Spring Bean

    private static Class<?> loadClassOrThrow(String name) throws DebugException {
        try {
            return loadClass(name);
        } catch (ClassNotFoundException e) {
            throw new DebugException(404, "class not found: " + name);
        }
    }

    private static Class<?> loadClass(String name) throws ClassNotFoundException {
        ClassNotFoundException last = null;
        for (ClassLoader loader : candidateLoaders()) {
            try {
                return Class.forName(name, false, loader);
            } catch (ClassNotFoundException e) {
                last = e;
            }
        }
        throw last != null ? last : new ClassNotFoundException(name);
    }

    private static List<ClassLoader> candidateLoaders() {
        Set<ClassLoader> loaders = new LinkedHashSet<>();
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        if (context != null) {
            loaders.add(context);
        }
        ClassLoader own = DebugToolkit.class.getClassLoader();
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

    private static Object resolveBean(String beanName) throws DebugException {
        Class<?> registry;
        try {
            registry = loadClass(SPRING_CONTEXT_REGISTRY);
        } catch (ClassNotFoundException e) {
            throw new DebugException(404, "Spring plugin is not on the classpath, cannot resolve bean: " + beanName);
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
            throw new DebugException(500, "cannot query active Spring contexts: " + describe(e));
        }
        if (contexts.isEmpty()) {
            throw new DebugException(404, "no active Spring application context, cannot resolve bean: " + beanName);
        }
        for (Object context : contexts) {
            try {
                Method getBean = findExactMethod(context.getClass(), "getBean", String.class);
                if (getBean == null) {
                    continue;
                }
                makeAccessible(getBean);
                return getBean.invoke(context, beanName);
            } catch (InvocationTargetException e) {
                // 当前上下文没有该 bean（NoSuchBeanDefinitionException 等），尝试下一个上下文
            } catch (ReflectiveOperationException | RuntimeException e) {
                // 同上，隔离单个上下文的异常
            }
        }
        throw new DebugException(404, "no bean named '" + beanName + "' found in active Spring context(s)");
    }

    private static Method findExactMethod(Class<?> type, String name, Class<?> paramType) {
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

    // ------------------------------------------------------------------ 方法解析与参数转换

    private record Resolved(Method method, Object[] args) {
    }

    private static Resolved resolveMethod(Class<?> type, String name, List<String> args) throws DebugException {
        LinkedHashMap<String, Method> candidates = new LinkedHashMap<>();
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (matches(method, name, args.size())) {
                    candidates.putIfAbsent(signatureKey(method), method);
                }
            }
        }
        for (Class<?> iface : collectInterfaces(type)) {
            for (Method method : iface.getMethods()) {
                if (matches(method, name, args.size())) {
                    candidates.putIfAbsent(signatureKey(method), method);
                }
            }
        }
        for (Method method : type.getMethods()) {
            if (matches(method, name, args.size())) {
                candidates.putIfAbsent(signatureKey(method), method);
            }
        }
        if (candidates.isEmpty()) {
            throw new DebugException(404, "method not found: " + name + " with " + args.size()
                    + " argument(s) on " + type.getName());
        }

        Method best = null;
        Object[] bestArgs = null;
        int bestScore = Integer.MIN_VALUE;
        String lastConversionError = null;
        for (Method candidate : candidates.values()) {
            try {
                Object[] converted = convertArguments(candidate, args);
                int score = score(candidate, args);
                if (score > bestScore) {
                    best = candidate;
                    bestArgs = converted;
                    bestScore = score;
                }
            } catch (ConversionException e) {
                lastConversionError = e.getMessage();
            }
        }
        if (best == null) {
            throw new DebugException(400, "cannot convert arguments for " + name + ": "
                    + (lastConversionError == null ? "no matching parameter types" : lastConversionError));
        }
        makeAccessible(best);
        return new Resolved(best, bestArgs);
    }

    private static boolean matches(Method method, String name, int argc) {
        return method.getName().equals(name) && method.getParameterCount() == argc && !method.isBridge();
    }

    private static String signatureKey(Method method) {
        StringBuilder sb = new StringBuilder(method.getName()).append('(');
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(types[i].getName());
        }
        return sb.append(')').toString();
    }

    private static List<Class<?>> collectInterfaces(Class<?> type) {
        LinkedHashSet<Class<?>> interfaces = new LinkedHashSet<>();
        collectInterfaces(type, interfaces);
        return new ArrayList<>(interfaces);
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
            if (!Modifier.isPublic(method.getModifiers()) || !Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
                method.setAccessible(true);
            }
        } catch (RuntimeException ignored) {
            // 模块限制等情况下保持原样，invoke 时再报错
        }
    }

    private static Object instantiate(Class<?> type) throws DebugException {
        try {
            Constructor<?> constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (NoSuchMethodException e) {
            throw new DebugException(500, "cannot instantiate " + type.getName()
                    + ": no no-arg constructor; use bean mode for Spring beans");
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new DebugException(500, "cannot instantiate " + type.getName() + ": "
                    + cause.getClass().getName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage()), cause);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new DebugException(500, "cannot instantiate " + type.getName() + ": " + e, e);
        }
    }

    private static Object[] convertArguments(Method method, List<String> args) throws ConversionException {
        Class<?>[] types = method.getParameterTypes();
        Object[] converted = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            converted[i] = convertArg(args.get(i), types[i]);
        }
        return converted;
    }

    private static int score(Method method, List<String> args) {
        Class<?>[] types = method.getParameterTypes();
        int score = 0;
        for (int i = 0; i < types.length; i++) {
            String raw = args.get(i);
            Class<?> target = types[i];
            if (raw == null) {
                score += target.isPrimitive() ? -1 : 1;
            } else if (target == String.class) {
                score += 5;
            } else if (target == int.class || target == Integer.class
                    || target == long.class || target == Long.class
                    || target == short.class || target == Short.class
                    || target == byte.class || target == Byte.class
                    || target == boolean.class || target == Boolean.class
                    || target == double.class || target == Double.class
                    || target == float.class || target == Float.class
                    || target == char.class || target == Character.class) {
                score += 3;
            } else if (target.isEnum()) {
                score += 3;
            } else if (target.isArray()) {
                score += 2;
            } else {
                score += 1;
            }
        }
        if (Modifier.isAbstract(method.getModifiers())) {
            score -= 100;
        }
        if (Modifier.isPublic(method.getModifiers())) {
            score += 1;
        }
        return score;
    }

    private static Object convertArg(String raw, Class<?> target) throws ConversionException {
        if (raw == null) {
            if (target.isPrimitive()) {
                throw new ConversionException("null cannot be converted to " + target.getName());
            }
            return null;
        }
        if (target == String.class) {
            return raw;
        }
        if (target == int.class || target == Integer.class) {
            return parseInt(raw, target);
        }
        if (target == long.class || target == Long.class) {
            return parseLong(raw, target);
        }
        if (target == short.class || target == Short.class) {
            return (short) parseInt(raw, target);
        }
        if (target == byte.class || target == Byte.class) {
            return (byte) parseInt(raw, target);
        }
        if (target == double.class || target == Double.class) {
            return parseDouble(raw, target);
        }
        if (target == float.class || target == Float.class) {
            return (float) parseDouble(raw, target);
        }
        if (target == boolean.class || target == Boolean.class) {
            String trimmed = raw.trim();
            if ("true".equalsIgnoreCase(trimmed)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(trimmed)) {
                return Boolean.FALSE;
            }
            throw new ConversionException("cannot convert '" + raw + "' to boolean");
        }
        if (target == char.class || target == Character.class) {
            if (raw.length() != 1) {
                throw new ConversionException("cannot convert '" + raw + "' to char (expected single character)");
            }
            return raw.charAt(0);
        }
        if (target.isEnum()) {
            return convertEnum(raw, target);
        }
        if (target.isArray()) {
            return convertArray(raw, target);
        }
        if (target == Object.class || target.isAssignableFrom(String.class)) {
            return raw;
        }
        throw new ConversionException("unsupported parameter type " + target.getName());
    }

    private static Object parseInt(String raw, Class<?> target) throws ConversionException {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new ConversionException("cannot convert '" + raw + "' to " + target.getSimpleName());
        }
    }

    private static Object parseLong(String raw, Class<?> target) throws ConversionException {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new ConversionException("cannot convert '" + raw + "' to " + target.getSimpleName());
        }
    }

    private static Object parseDouble(String raw, Class<?> target) throws ConversionException {
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            throw new ConversionException("cannot convert '" + raw + "' to " + target.getSimpleName());
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object convertEnum(String raw, Class<?> target) throws ConversionException {
        String trimmed = raw.trim();
        try {
            return Enum.valueOf((Class<? extends Enum>) target, trimmed);
        } catch (IllegalArgumentException exactFailed) {
            String upper = trimmed.toUpperCase(Locale.ROOT);
            for (Object constant : target.getEnumConstants()) {
                if (((Enum<?>) constant).name().equalsIgnoreCase(trimmed)
                        || ((Enum<?>) constant).name().toUpperCase(Locale.ROOT).equals(upper)) {
                    return constant;
                }
            }
            throw new ConversionException("cannot convert '" + raw + "' to enum " + target.getName());
        }
    }

    private static Object convertArray(String raw, Class<?> target) throws ConversionException {
        Class<?> component = target.getComponentType();
        if (raw.isEmpty()) {
            return Array.newInstance(component, 0);
        }
        String[] parts = raw.split(",", -1);
        Object array = Array.newInstance(component, parts.length);
        for (int i = 0; i < parts.length; i++) {
            Array.set(array, i, convertArg(parts[i].trim(), component));
        }
        return array;
    }

    private static String describe(Throwable t) {
        Throwable cause = t instanceof InvocationTargetException && t.getCause() != null ? t.getCause() : t;
        return cause.getClass().getName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
    }

    private static final class ConversionException extends Exception {

        private static final long serialVersionUID = 1L;

        ConversionException(String message) {
            super(message);
        }
    }

    // ------------------------------------------------------------------ 轻量 JSON 解析

    private static final class JsonParser {

        private final String text;
        private int pos;

        private JsonParser(String text) {
            this.text = text;
        }

        private boolean atEnd() {
            return pos >= text.length();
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

        private Object parseValue() {
            skipWhitespace();
            if (atEnd()) {
                throw new IllegalArgumentException("unexpected end of input");
            }
            char c = text.charAt(pos);
            switch (c) {
                case '{':
                    return parseObject();
                case '[':
                    return parseArray();
                case '"':
                    return parseString();
                case 't':
                    expectLiteral("true");
                    return Boolean.TRUE;
                case 'f':
                    expectLiteral("false");
                    return Boolean.FALSE;
                case 'n':
                    expectLiteral("null");
                    return null;
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        return parseNumber();
                    }
                    throw new IllegalArgumentException("unexpected character '" + c + "' at position " + pos);
            }
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (!atEnd() && text.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                if (atEnd() || text.charAt(pos) != '"') {
                    throw new IllegalArgumentException("expected object key at position " + pos);
                }
                String key = parseString();
                skipWhitespace();
                if (atEnd() || text.charAt(pos) != ':') {
                    throw new IllegalArgumentException("expected ':' at position " + pos);
                }
                pos++;
                map.put(key, parseValue());
                skipWhitespace();
                if (atEnd()) {
                    throw new IllegalArgumentException("unterminated object");
                }
                char sep = text.charAt(pos++);
                if (sep == '}') {
                    return map;
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("expected ',' or '}' at position " + (pos - 1));
                }
            }
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (!atEnd() && text.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWhitespace();
                if (atEnd()) {
                    throw new IllegalArgumentException("unterminated array");
                }
                char sep = text.charAt(pos++);
                if (sep == ']') {
                    return list;
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("expected ',' or ']' at position " + (pos - 1));
                }
            }
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (atEnd()) {
                    throw new IllegalArgumentException("unterminated string");
                }
                char c = text.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                if (atEnd()) {
                    throw new IllegalArgumentException("unterminated escape sequence");
                }
                char esc = text.charAt(pos++);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (pos + 4 > text.length()) {
                            throw new IllegalArgumentException("invalid unicode escape at position " + pos);
                        }
                        try {
                            sb.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                        } catch (NumberFormatException e) {
                            throw new IllegalArgumentException("invalid unicode escape at position " + pos);
                        }
                        pos += 4;
                    }
                    default -> throw new IllegalArgumentException("invalid escape '\\" + esc + "' at position " + (pos - 1));
                }
            }
        }

        private Object parseNumber() {
            int start = pos;
            if (text.charAt(pos) == '-') {
                pos++;
            }
            int digitsStart = pos;
            while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                pos++;
            }
            if (pos == digitsStart) {
                throw new IllegalArgumentException("invalid number at position " + start);
            }
            boolean floating = false;
            if (pos < text.length() && text.charAt(pos) == '.') {
                floating = true;
                pos++;
                int fracStart = pos;
                while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                    pos++;
                }
                if (pos == fracStart) {
                    throw new IllegalArgumentException("invalid number at position " + start);
                }
            }
            if (pos < text.length() && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
                floating = true;
                pos++;
                if (pos < text.length() && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                    pos++;
                }
                if (pos == expStart) {
                    throw new IllegalArgumentException("invalid number at position " + start);
                }
            }
            String raw = text.substring(start, pos);
            if (!floating) {
                try {
                    return Long.parseLong(raw);
                } catch (NumberFormatException ignored) {
                    // 超出 long 范围时退化为 double
                }
            }
            return Double.parseDouble(raw);
        }

        private void expectLiteral(String literal) {
            if (!text.startsWith(literal, pos)) {
                throw new IllegalArgumentException("invalid literal at position " + pos);
            }
            pos += literal.length();
        }
    }
}
