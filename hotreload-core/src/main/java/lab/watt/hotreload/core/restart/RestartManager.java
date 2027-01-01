package lab.watt.hotreload.core.restart;

import lab.watt.hotreload.core.HotReloadLog;
import lab.watt.hotreload.core.redefine.RedefinitionResult;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * 应用内快速重启（Fast Restart）管理器：当热重载失败且属于「必须重启」类时，在当前 JVM 进程内
 * 关闭活跃 Spring 上下文、新建 {@link RestartClassLoader} 并重新调用 main，实现不断开 JVM 的重启。
 *
 * <p>触发链路：{@code ReloadCoordinator.flush()} 拿到 {@link RedefinitionResult} 后，若
 * {@link #requiresRestart(RedefinitionResult)} 命中则调用 {@link #onRestartRequired(RedefinitionResult)}
 * （异步线程执行，不阻塞调度线程），最终走 {@link #restart()}。</p>
 *
 * <p>启动形态：</p>
 * <ul>
 *   <li>{@code java -cp ... MainClass [args]}：{@code sun.java.command} 首 token 为主类名，用新的
 *       {@link RestartClassLoader} 加载主类（watch roots 内 child-first）并调用 main。</li>
 *   <li>{@code java -jar app.jar [args]}（含 Spring Boot fat-jar）：{@code sun.java.command} 首 token 为 jar 路径
 *       （也兼容带 {@code -jar} 前缀的字符串），解析 jar 的 {@code MANIFEST.MF} 读取 {@code Main-Class}；
 *       主类（如 {@code org.springframework.boot.loader.launch.JarLauncher}）位于 jar 根，由 {@code parentLoader}
 *       （生产默认 system class loader，{@code java -jar} 时 {@code java.class.path} 即该 jar）加载并调用 main，
 *       由 Spring Boot 启动器创建新的 LaunchedClassLoader 读取重建后的 jar；TCCL 同样设为新的
 *       {@link RestartClassLoader}。前提是原 jar 已被重新构建（fat-jar 场景由 FatJarWatcher 监听并回放，
 *       重启后新启动器从重建后的 jar 加载类）。</li>
 *   <li>{@code java -m module/MainClass [args]} / {@code --module module/MainClass}：解析斜杠后的主类名，
 *       通过新的 {@link RestartClassLoader} 加载并调用 main；兼容部分 JDK 仅记录 {@code module/MainClass} 的形态。</li>
 *   <li>{@code java @argfile ...}：展开 JDK argfile（单双引号与 # 注释），再按上述形态解析；jar 缺失、
 *       无 {@code Main-Class} 或无法解析的启动命令记 warn 并跳过（不关闭上下文）。</li>
 * </ul>
 *
 * <p>限制与风险：</p>
 * <ul>
 *   <li>仅关闭 Spring 上下文（反射调用 spring 插件的 {@code SpringContextRegistry.getActiveContexts()} 并逐个
 *       {@code close()}）；非 Spring 应用无法主动释放旧资源，只能依赖 main 自身逻辑或手动重启进程。</li>
 *   <li>旧的非 daemon 线程、静态状态、ThreadLocal、JDK 全局缓存可能残留；旧 ClassLoader 引用也可能泄漏。</li>
 *   <li>默认连续最多重启 3 次（冷却 1 秒、60 秒无重启后连续计数重置），超过后仅告警不再自动重启，防止崩溃循环。</li>
 *   <li>同一时刻只允许一次重启（{@link AtomicBoolean} 防重入）；同一批失败只触发一次。</li>
 * </ul>
 */
public final class RestartManager {

    static final int DEFAULT_MAX_CONSECUTIVE_RESTARTS = 3;
    static final long DEFAULT_MIN_INTERVAL_MILLIS = 1000L;
    static final long DEFAULT_CONSECUTIVE_WINDOW_MILLIS = 60_000L;

    private static final String SPRING_REGISTRY_CLASS = "lab.watt.hotreload.plugin.spring.SpringContextRegistry";
    private static final String MAIN_THREAD_NAME = "hotreload-restart-main";
    private static final String TRIGGER_THREAD_NAME = "hotreload-fast-restart";

    /**
     * 「必须重启」类 hint 关键字：对应 ClassRedefinitionEngine 的 RESTART_HINT / JBR_HINT /
     * NOT_MODIFIABLE_HINT 以及匿名类漂移等重启提示。
     */
    private static final List<String> RESTART_HINT_KEYWORDS = List.of(
            "重启", "需要 JetBrains Runtime", "不可重定义", "被 JVM 拒绝");

    /**
     * 解析后的启动命令：{@code -cp} 模式带主类名，{@code -jar} 模式带 jar 绝对路径（此时 {@code mainClass} 为 null，
     * 需在重启前从 jar 的 {@code MANIFEST.MF} 解析 {@code Main-Class}）；args 为 main 参数。
     */
    record MainCommand(String mainClass, Path jarPath, List<String> args) {
        MainCommand {
            args = List.copyOf(args);
        }

        MainCommand(String mainClass, List<String> args) {
            this(mainClass, null, args);
        }

        /**
         * 是否为 {@code java -jar} 启动形态。
         */
        boolean isJarLaunch() {
            return jarPath != null;
        }
    }

    private final List<Path> watchRoots;
    private final boolean enabled;
    private final Runnable contextCloser;
    private final ClassLoader parentLoader;
    private final int maxConsecutiveRestarts;
    private final long minIntervalMillis;
    private final long consecutiveWindowMillis;

    private final AtomicBoolean restarting = new AtomicBoolean();
    private final Object stateLock = new Object();
    private volatile long lastRestartAt;
    private volatile int consecutiveRestarts;
    private volatile int totalRestarts;
    private volatile RestartClassLoader currentLoader;

    /**
     * 生产用构造器：parent 使用系统类加载器，context closer 通过反射关闭 Spring 上下文。
     *
     * @param watchRoots 应用输出目录（RestartClassLoader child-first 范围）
     * @param enabled    是否启用快速重启（对应 {@code hotreload.fast-restart}）
     */
    public RestartManager(List<Path> watchRoots, boolean enabled) {
        this(watchRoots, enabled, RestartManager::closeSpringContexts, ClassLoader.getSystemClassLoader(),
                DEFAULT_MAX_CONSECUTIVE_RESTARTS, DEFAULT_MIN_INTERVAL_MILLIS, DEFAULT_CONSECUTIVE_WINDOW_MILLIS);
    }

    /**
     * 测试用构造器：可注入 context closer 与 parent classloader。
     */
    RestartManager(List<Path> watchRoots, boolean enabled, Runnable contextCloser, ClassLoader parentLoader) {
        this(watchRoots, enabled, contextCloser, parentLoader,
                DEFAULT_MAX_CONSECUTIVE_RESTARTS, DEFAULT_MIN_INTERVAL_MILLIS, DEFAULT_CONSECUTIVE_WINDOW_MILLIS);
    }

    RestartManager(List<Path> watchRoots, boolean enabled, Runnable contextCloser, ClassLoader parentLoader,
                   int maxConsecutiveRestarts, long minIntervalMillis) {
        this(watchRoots, enabled, contextCloser, parentLoader,
                maxConsecutiveRestarts, minIntervalMillis, DEFAULT_CONSECUTIVE_WINDOW_MILLIS);
    }

    RestartManager(List<Path> watchRoots, boolean enabled, Runnable contextCloser, ClassLoader parentLoader,
                   int maxConsecutiveRestarts, long minIntervalMillis, long consecutiveWindowMillis) {
        this.watchRoots = watchRoots == null ? List.of() : List.copyOf(watchRoots);
        this.enabled = enabled;
        this.contextCloser = contextCloser == null ? () -> { } : contextCloser;
        this.parentLoader = parentLoader == null ? ClassLoader.getSystemClassLoader() : parentLoader;
        this.maxConsecutiveRestarts = Math.max(1, maxConsecutiveRestarts);
        this.minIntervalMillis = Math.max(0L, minIntervalMillis);
        this.consecutiveWindowMillis = Math.max(0L, consecutiveWindowMillis);
    }

    /**
     * 判断一轮重定义结果是否属于「必须重启」：failed 非空且 failureHints 命中重启类提示。
     * JBR 未开启时的结构类失败（JBR_HINT）也属于需要重启语义（快速重启兜底）。
     */
    public static boolean requiresRestart(RedefinitionResult result) {
        if (result == null || result.failed() == null || result.failed().isEmpty()
                || result.failureHints() == null || result.failureHints().isEmpty()) {
            return false;
        }
        for (String hint : result.failureHints()) {
            if (hint == null) {
                continue;
            }
            for (String keyword : RESTART_HINT_KEYWORDS) {
                if (hint.contains(keyword)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 解析 {@code sun.java.command}：
     * <ul>
     *   <li>{@code -jar} 形态：{@code java -jar app.jar [args]} 下首 token 为 jar 路径（相对或绝对路径，
     *       也兼容字符串中保留 {@code -jar} 前缀的情况，如 {@code -jar app.jar [args]}），解析为 jar 绝对路径 + 剩余参数；
     *       {@code mainClass} 留空，由 {@link #readJarMainClass(Path)} 从 {@code MANIFEST.MF} 读取。</li>
     *   <li>{@code -cp} 形态：首 token 为主类名，其余为 main 参数。</li>
     *   <li>{@code -m module/MainClass} / {@code --module module/MainClass}：解析斜杠后的主类名 + 剩余参数
     *       （module 启动下若主类位于 watchRoots/classpath 可正常快速重启；模块路径类依赖由父加载器提供）。</li>
     *   <li>{@code @argfile}：展开 JDK argfile（支持单双引号与 # 注释）后递归解析，最多展开一层。</li>
     *   <li>其它非标准启动形式（缺少参数、{@code -cp ...}、仅 {@code -jar} 无路径等）返回 null（不支持）。</li>
     * </ul>
     */
    static MainCommand parseJavaCommand(String rawCommand) {
        if (rawCommand == null) {
            return null;
        }
        String trimmed = rawCommand.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        List<String> tokens = new ArrayList<>(List.of(trimmed.split("\\s+")));
        return parseJavaTokens(tokens, 0);
    }

    private static MainCommand parseJavaTokens(List<String> tokens, int argfileDepth) {
        if (tokens == null || tokens.isEmpty()) {
            return null;
        }
        String first = tokens.get(0);
        if (first.startsWith("@")) {
            if (argfileDepth >= 2) {
                return null;
            }
            List<String> expanded = readArgFile(first.substring(1));
            if (expanded == null || expanded.isEmpty()) {
                return null;
            }
            return parseJavaTokens(expanded, argfileDepth + 1);
        }
        if ("-m".equals(first) || "--module".equals(first)) {
            if (tokens.size() < 2) {
                return null;
            }
            String mainClass = moduleMainClass(tokens.get(1));
            if (mainClass == null) {
                return null;
            }
            return new MainCommand(mainClass, tokens.subList(2, tokens.size()));
        }

        // -jar 形态：确定 jar 路径 token 与参数起始下标
        String jarToken = null;
        int argsStart = 1;
        if ("-jar".equals(first)) {
            if (tokens.size() < 2) {
                return null;
            }
            jarToken = tokens.get(1);
            argsStart = 2;
        } else if (!first.startsWith("-") && !first.startsWith("@")
                && first.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            jarToken = first;
            argsStart = 1;
        }
        if (jarToken != null) {
            Path jarPath = toAbsoluteJarPath(jarToken);
            if (jarPath == null) {
                return null;
            }
            return new MainCommand(null, jarPath, tokens.subList(argsStart, tokens.size()));
        }

        // 无 -m 前缀的 module/mainClass（部分 JDK 启动形态 sun.java.command 只记录主类 spec）
        if (!first.startsWith("-") && first.indexOf('/') > 0 && first.indexOf('\\') < 0) {
            String mainClass = moduleMainClass(first);
            if (mainClass != null) {
                return new MainCommand(mainClass, tokens.subList(1, tokens.size()));
            }
        }

        if (first.startsWith("-") || first.startsWith("@")
                || first.contains("/") || first.contains("\\")) {
            return null;
        }
        return new MainCommand(first, tokens.subList(1, tokens.size()));
    }

    private static String moduleMainClass(String moduleMain) {
        if (moduleMain == null || moduleMain.startsWith("-") || moduleMain.startsWith("@")) {
            return null;
        }
        int slash = moduleMain.indexOf('/');
        if (slash <= 0 || slash != moduleMain.lastIndexOf('/') || slash == moduleMain.length() - 1) {
            return null;
        }
        String module = moduleMain.substring(0, slash);
        String mainClass = moduleMain.substring(slash + 1);
        if (module.isBlank() || mainClass.isBlank() || mainClass.startsWith("-")) {
            return null;
        }
        return mainClass;
    }

    /**
     * 展开 @argfile：支持引号包裹参数与 # 开头注释；文件不存在/不可读返回 null。
     */
    private static List<String> readArgFile(String pathToken) {
        if (pathToken == null || pathToken.isBlank()) {
            HotReloadLog.warn("fast restart skipped: empty @argfile path");
            return null;
        }
        try {
            Path argFile = Paths.get(pathToken).toAbsolutePath().normalize();
            if (!Files.isRegularFile(argFile)) {
                HotReloadLog.warn("fast restart skipped: @argfile not found: " + argFile);
                return null;
            }
            return tokenizeArgFile(Files.readString(argFile));
        } catch (IOException | RuntimeException e) {
            HotReloadLog.warn("fast restart skipped: cannot read @argfile " + pathToken + ": " + e);
            return null;
        }
    }

    static List<String> tokenizeArgFile(String content) {
        List<String> tokens = new ArrayList<>();
        if (content == null || content.isEmpty()) {
            return tokens;
        }
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean hasToken = false;
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                } else {
                    current.append(c);
                }
                continue;
            }
            if (inDouble) {
                if (c == '"') {
                    inDouble = false;
                } else if (c == '\\' && i + 1 < content.length()) {
                    current.append(content.charAt(++i));
                } else {
                    current.append(c);
                }
                continue;
            }
            if (c == '#') {
                // 注释到行尾
                while (i < content.length() && content.charAt(i) != '\n' && content.charAt(i) != '\r') {
                    i++;
                }
                if (hasToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    hasToken = false;
                }
                continue;
            }
            if (Character.isWhitespace(c)) {
                if (hasToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    hasToken = false;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                inSingle = c == '\'';
                inDouble = c == '"';
                hasToken = true;
                continue;
            }
            current.append(c);
            hasToken = true;
        }
        if (hasToken) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /**
     * 把 jar 路径 token 解析为绝对规范化路径；非法路径或明显不是路径（以 '-' 开头）返回 null。
     */
    private static Path toAbsoluteJarPath(String jarToken) {
        if (jarToken == null || jarToken.isEmpty() || jarToken.startsWith("-")) {
            return null;
        }
        try {
            return Paths.get(jarToken).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            return null;
        }
    }

    /**
     * 读取 jar 的 {@code MANIFEST.MF} 中的 {@code Main-Class}；文件不存在、不是合法 jar、缺少 manifest 或
     * Main-Class 时记录 warn 并返回 null（视为不支持 -jar 快速重启）。
     */
    static String readJarMainClass(Path jarPath) {
        if (jarPath == null) {
            return null;
        }
        if (!Files.isRegularFile(jarPath)) {
            HotReloadLog.warn("fast restart skipped: jar not found: " + jarPath);
            return null;
        }
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            Manifest manifest = jar.getManifest();
            if (manifest == null) {
                HotReloadLog.warn("fast restart skipped: jar has no MANIFEST.MF: " + jarPath);
                return null;
            }
            String mainClass = manifest.getMainAttributes().getValue(Attributes.Name.MAIN_CLASS);
            if (mainClass == null || mainClass.trim().isEmpty()) {
                HotReloadLog.warn("fast restart skipped: jar MANIFEST.MF has no Main-Class: " + jarPath);
                return null;
            }
            return mainClass.trim();
        } catch (IOException | RuntimeException e) {
            HotReloadLog.warn("fast restart skipped: cannot read jar manifest " + jarPath + ": " + e, e);
            return null;
        }
    }

    /**
     * ReloadCoordinator 在重定义结果命中重启条件时调用：异步执行快速重启，不阻塞调度线程。
     */
    public void onRestartRequired(RedefinitionResult result) {
        if (!enabled) {
            HotReloadLog.debug("fast restart disabled (hotreload.fast-restart=false), skip restart");
            return;
        }
        if (!requiresRestart(result)) {
            return;
        }
        HotReloadLog.warn("hot reload requires restart, scheduling fast restart: hints="
                + result.failureHints());
        scheduleFastRestart();
    }

    /**
     * 插件/监听器主动请求重启兜底（如 fat-jar 内 BOOT-INF/lib 依赖变化、Hibernate 实体结构变更）：
     * 异步执行快速重启，不阻塞调用线程。
     */
    public void requestRestart(String reason) {
        if (!enabled) {
            HotReloadLog.debug("fast restart disabled (hotreload.fast-restart=false), skip restart: " + reason);
            return;
        }
        HotReloadLog.warn("hot reload requires restart, scheduling fast restart: " + reason);
        scheduleFastRestart();
    }

    private void scheduleFastRestart() {
        Thread trigger = new Thread(() -> {
            try {
                if (!restart()) {
                    HotReloadLog.warn("fast restart was not triggered (disabled, unsupported launch, in progress or throttled)");
                }
            } catch (Throwable t) {
                HotReloadLog.warn("fast restart failed: " + t, t);
            }
        }, TRIGGER_THREAD_NAME);
        trigger.setDaemon(true);
        trigger.start();
    }

    /**
     * 同步执行快速重启编排：关闭活跃上下文 → 新建 RestartClassLoader → 新线程重新调用 main。
     * main 在名为 {@code hotreload-restart-main} 的非 daemon 线程中执行（与原应用 main 线程语义一致，
     * 新应用的 Spring 非 daemon 线程可维持 JVM 运行）。
     *
     * @return true 表示已触发重启（main 线程已启动）；false 表示被禁用、不支持、重入或限流
     */
    public boolean restart() {
        if (!enabled) {
            HotReloadLog.debug("fast restart disabled (hotreload.fast-restart=false)");
            return false;
        }
        MainCommand command = parseJavaCommand(System.getProperty("sun.java.command"));
        if (command == null) {
            HotReloadLog.warn("fast restart skipped: unsupported launch command, only 'java -cp ... MainClass', "
                    + "'java -jar app.jar', 'java -m module/MainClass' and '@argfile' are supported: "
                    + System.getProperty("sun.java.command"));
            return false;
        }
        // -jar 模式先解析出 Main-Class；读取失败视为不支持，在关闭上下文/计次之前直接跳过
        String mainClass = command.isJarLaunch() ? readJarMainClass(command.jarPath()) : command.mainClass();
        if (mainClass == null) {
            return false;
        }
        if (!restarting.compareAndSet(false, true)) {
            HotReloadLog.debug("fast restart already in progress, skip duplicate trigger");
            return false;
        }
        try {
            synchronized (stateLock) {
                long now = System.currentTimeMillis();
                if (consecutiveWindowMillis > 0L && lastRestartAt > 0L
                        && now - lastRestartAt > consecutiveWindowMillis) {
                    consecutiveRestarts = 0;
                }
                if (minIntervalMillis > 0L && lastRestartAt > 0L && now - lastRestartAt < minIntervalMillis) {
                    HotReloadLog.warn("fast restart skipped: within cooldown (" + (now - lastRestartAt)
                            + "ms < " + minIntervalMillis + "ms)");
                    return false;
                }
                if (consecutiveRestarts >= maxConsecutiveRestarts) {
                    HotReloadLog.warn("fast restart skipped: reached max consecutive restarts ("
                            + maxConsecutiveRestarts + "), please restart the application manually");
                    return false;
                }
                lastRestartAt = now;
                consecutiveRestarts++;
            }

            // 1) 关闭活跃 Spring 上下文：逐个隔离，失败不阻止后续重启
            try {
                contextCloser.run();
            } catch (Throwable t) {
                HotReloadLog.warn("failed to close active contexts before fast restart: " + t, t);
            }

            // 2) 新建 RestartClassLoader（旧 loader 不显式 close，避免残留线程加载资源失败；由 GC 回收）
            RestartClassLoader loader = new RestartClassLoader(watchRoots, parentLoader);
            currentLoader = loader;

            // 3) 新线程启动 main：使用非 daemon 线程，避免原 main 线程已退出时新应用无法维持 JVM。
            // 主类加载器：-cp 模式用新的 RestartClassLoader（watch roots 内 child-first 加载新类）；
            // -jar 模式用 parentLoader（生产为 system class loader，java -jar 时 java.class.path 即该 jar，
            // 可加载 jar 根下的 Spring Boot 启动器，如 org.springframework.boot.loader.launch.JarLauncher），
            // 由它调用 main(args) 创建新的 LaunchedClassLoader 读取重建后的 jar。
            // 两种模式都把 TCCL 设为新的 RestartClassLoader（Spring Boot Launcher.launch 会再把 TCCL 切到新建的
            // LaunchedClassLoader）。
            boolean jarLaunch = command.isJarLaunch();
            ClassLoader mainClassLoader = jarLaunch ? parentLoader : loader;
            String[] args = command.args().toArray(new String[0]);
            String resolvedMainClass = mainClass;
            Thread mainThread = new Thread(
                    () -> invokeMain(resolvedMainClass, args, mainClassLoader, loader), MAIN_THREAD_NAME);
            mainThread.setDaemon(false);
            mainThread.start();

            totalRestarts++;
            HotReloadLog.info("fast restart triggered: " + (jarLaunch ? "jar=" + command.jarPath() + ", " : "")
                    + "mainClass=" + resolvedMainClass + ", args=" + command.args()
                    + ", attempt=" + consecutiveRestarts + "/" + maxConsecutiveRestarts
                    + ", watchRoots=" + watchRoots);
            return true;
        } catch (Throwable t) {
            HotReloadLog.warn("fast restart failed: " + t, t);
            return false;
        } finally {
            restarting.set(false);
        }
    }

    private static void invokeMain(String mainClass, String[] args, ClassLoader mainClassLoader, ClassLoader tccl) {
        Thread current = Thread.currentThread();
        current.setContextClassLoader(tccl);
        try {
            Class<?> mainType = Class.forName(mainClass, true, mainClassLoader);
            Method main = mainType.getMethod("main", String[].class);
            if (!Modifier.isStatic(main.getModifiers())) {
                HotReloadLog.warn("fast restart failed: main method is not static: " + mainClass);
                return;
            }
            main.invoke(null, (Object) args);
            HotReloadLog.info("fast restart main returned: " + mainClass);
        } catch (InvocationTargetException e) {
            Throwable target = e.getTargetException() == null ? e : e.getTargetException();
            HotReloadLog.warn("fast restart main failed: " + mainClass + ": " + target, target);
        } catch (Throwable t) {
            HotReloadLog.warn("fast restart main failed: " + mainClass + ": " + t, t);
        }
    }

    // ------------------------------------------------------------------
    // Spring 上下文关闭（反射调用插件，class/method 不存在则跳过）
    // ------------------------------------------------------------------

    private static void closeSpringContexts() {
        Object contexts = loadActiveSpringContexts();
        if (contexts == null) {
            return;
        }
        if (!(contexts instanceof Iterable<?> iterable)) {
            HotReloadLog.warn("unexpected SpringContextRegistry.getActiveContexts result: "
                    + contexts.getClass().getName());
            return;
        }
        int closed = 0;
        for (Object context : iterable) {
            if (context == null) {
                continue;
            }
            try {
                invokeClose(context);
                closed++;
            } catch (Throwable t) {
                HotReloadLog.warn("failed to close Spring context " + context.getClass().getName() + ": " + t, t);
            }
        }
        HotReloadLog.info("closed " + closed + " active Spring context(s) before fast restart");
    }

    private static Object loadActiveSpringContexts() {
        try {
            Class<?> registry = Class.forName(SPRING_REGISTRY_CLASS, true, RestartManager.class.getClassLoader());
            Method method = registry.getMethod("getActiveContexts");
            return method.invoke(null);
        } catch (ClassNotFoundException e) {
            HotReloadLog.debug("Spring plugin not present, skip closing Spring contexts");
            return null;
        } catch (Throwable t) {
            HotReloadLog.warn("cannot read active Spring contexts: " + t, t);
            return null;
        }
    }

    private static void invokeClose(Object context) throws Exception {
        Method close = findPublicMethod(context.getClass(), "close");
        if (close == null) {
            HotReloadLog.warn("Spring context has no public close() method: " + context.getClass().getName());
            return;
        }
        close.invoke(context);
    }

    /**
     * 在类/父类/接口层级中查找可访问的 public 无参方法，避免实现类非 public 时反射调用抛 IllegalAccessException。
     */
    private static Method findPublicMethod(Class<?> type, String name) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            if (Modifier.isPublic(current.getModifiers())) {
                try {
                    Method method = current.getMethod(name);
                    if (Modifier.isPublic(method.getModifiers())) {
                        return method;
                    }
                } catch (NoSuchMethodException ignored) {
                    // 继续查接口
                }
            }
            for (Class<?> iface : current.getInterfaces()) {
                Method method = findPublicMethod(iface, name);
                if (method != null) {
                    return method;
                }
            }
        }
        return null;
    }

    public boolean isEnabled() {
        return enabled;
    }

    int totalRestarts() {
        return totalRestarts;
    }

    int consecutiveRestarts() {
        return consecutiveRestarts;
    }

    RestartClassLoader currentLoader() {
        return currentLoader;
    }
}
