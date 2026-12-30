package lab.watt.hotreload.plugin.ecosystem;

import lab.watt.hotreload.core.HotReloadLog;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Locale;

/**
 * 日志配置热重载器：资源变更事件命中 Logback / Log4j2 配置文件时重新配置当前日志上下文。
 *
 * <p>所有日志框架依赖均通过反射 + 类存在守卫访问，不引入编译期依赖；缺失框架/上下文时安静跳过。
 * 单个文件/单个框架失败被隔离并记录日志，不影响其它资源与插件流程。</p>
 *
 * <ul>
 *     <li><b>Logback</b>（{@code logback.xml}/{@code logback-spring.xml}/{@code logback-test.xml} 等）：
 *     先用临时 {@code LoggerContext} + {@code JoranConfigurator} 预校验配置（语法/处理错误或未生成安全配置点
 *     判定为非法，不触碰运行中上下文）；校验通过后对运行中 {@code LoggerContext} 执行
 *     {@code reset()} 再用新配置重配。非法配置保留旧配置并告警。</li>
 *     <li><b>Log4j2</b>（{@code log4j2.xml}/{@code log4j2.properties}/{@code log4j2.yaml}/{@code log4j2.yml}/
 *     {@code log4j2.json} 等）：存在 {@code log4j-core} 时反射
 *     {@code LogManager.getContext(false)} 取得 {@code LoggerContext}，先 {@code setConfigLocation(URI)} 再
 *     {@code reconfigure()}；无 {@code log4j-core} 时静默跳过。</li>
 * </ul>
 */
final class LoggingConfigRefresher {

    private static final String LOGBACK_CONTEXT_CLASS = "ch.qos.logback.classic.LoggerContext";
    private static final String LOG4J2_CORE_CONTEXT_CLASS = "org.apache.logging.log4j.core.LoggerContext";
    private static final String SAFE_JORAN_CONFIGURATION = "SAFE_JORAN_CONFIGURATION";
    private static final String[] LOG4J2_CONFIG_NAMES = {
            "log4j2.xml", "log4j2.properties", "log4j2.yaml", "log4j2.yml", "log4j2.json"
    };

    private LoggingConfigRefresher() {
    }

    static void refresh(Collection<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return;
        }
        for (Path path : paths) {
            if (path == null) {
                continue;
            }
            try {
                String fileName = lowerFileName(path);
                if (fileName.isEmpty()) {
                    continue;
                }
                if (isLogbackConfig(fileName)) {
                    refreshLogback(path);
                } else if (isLog4j2Config(fileName)) {
                    refreshLog4j2(path);
                }
            } catch (Throwable t) {
                Throwable cause = unwrap(t);
                HotReloadLog.warn("[ecosystem] logging config refresh failed for " + path + ": " + cause, cause);
            }
        }
    }

    // ------------------------------------------------------------------
    // 文件名匹配
    // ------------------------------------------------------------------

    private static String lowerFileName(Path path) {
        Path fileName = path.getFileName();
        return fileName == null ? "" : fileName.toString().toLowerCase(Locale.ROOT);
    }

    private static boolean isLogbackConfig(String fileName) {
        if ("logback.xml".equals(fileName)
                || "logback-test.xml".equals(fileName)
                || "logback-spring.xml".equals(fileName)) {
            return true;
        }
        return fileName.startsWith("logback") && fileName.endsWith(".xml");
    }

    private static boolean isLog4j2Config(String fileName) {
        for (String name : LOG4J2_CONFIG_NAMES) {
            if (name.equals(fileName)) {
                return true;
            }
        }
        return fileName.startsWith("log4j2") && (fileName.endsWith(".xml")
                || fileName.endsWith(".properties")
                || fileName.endsWith(".yaml")
                || fileName.endsWith(".yml")
                || fileName.endsWith(".json"));
    }

    // ------------------------------------------------------------------
    // Logback
    // ------------------------------------------------------------------

    private static void refreshLogback(Path path) {
        if (!Files.isRegularFile(path)) {
            HotReloadLog.debug("[ecosystem] Logback config does not exist, skipped: " + path);
            return;
        }
        if (loadClass(LOGBACK_CONTEXT_CLASS) == null) {
            HotReloadLog.debug("[ecosystem] Logback is not on the classpath, skipped reload: " + path);
            return;
        }

        Object loggerFactory;
        Class<?> loggerContextClass;
        ClassLoader loader;
        try {
            Class<?> loggerFactoryClass = loadClass("org.slf4j.LoggerFactory");
            if (loggerFactoryClass == null) {
                HotReloadLog.debug("[ecosystem] SLF4J is not on the classpath, skipped Logback reload: " + path);
                return;
            }
            loggerFactory = loggerFactoryClass.getMethod("getILoggerFactory").invoke(null);
            if (loggerFactory == null) {
                HotReloadLog.debug("[ecosystem] SLF4J logger factory unavailable, skipped Logback reload: " + path);
                return;
            }
            loader = loggerFactory.getClass().getClassLoader();
            loggerContextClass = Class.forName(LOGBACK_CONTEXT_CLASS, false, loader);
            if (!loggerContextClass.isInstance(loggerFactory)) {
                HotReloadLog.debug("[ecosystem] active SLF4J binding is not Logback, skipped reload: " + path);
                return;
            }
        } catch (Throwable t) {
            HotReloadLog.debug("[ecosystem] Logback logger context lookup skipped: " + unwrap(t));
            return;
        }

        // 1. 临时上下文预校验：坏配置不触碰运行中上下文
        Object probeContext;
        try {
            probeContext = loggerContextClass.getConstructor().newInstance();
        } catch (Throwable t) {
            HotReloadLog.debug("[ecosystem] cannot create temporary Logback context, skipped reload: "
                    + unwrap(t));
            return;
        }
        try {
            configureLogback(loader, probeContext, path);
            if (contextHasErrors(probeContext) || !hasSafeConfiguration(probeContext)) {
                HotReloadLog.warn("[ecosystem] invalid Logback configuration " + path
                        + ", keeping current logging configuration");
                return;
            }
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[ecosystem] invalid Logback configuration " + path
                    + ", keeping current logging configuration: " + cause);
            return;
        } finally {
            stopContext(probeContext);
        }

        // 2. 校验通过：重置运行中上下文并用新配置重新加载
        try {
            Method reset = loggerContextClass.getMethod("reset");
            reset.invoke(loggerFactory);
            configureLogback(loader, loggerFactory, path);
            HotReloadLog.info("[ecosystem] reloaded Logback configuration: " + path);
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            try {
                configureLogback(loader, loggerFactory, path);
                HotReloadLog.info("[ecosystem] reloaded Logback configuration after retry: " + path);
            } catch (Throwable retry) {
                Throwable retryCause = unwrap(retry);
                HotReloadLog.warn("[ecosystem] failed to apply Logback configuration " + path
                        + " (previous config may be lost): " + retryCause, retryCause);
            }
        }
    }

    private static void configureLogback(ClassLoader loader, Object context, Path file) throws Exception {
        Class<?> joranClass = Class.forName("ch.qos.logback.classic.joran.JoranConfigurator", false, loader);
        Class<?> contextType = Class.forName("ch.qos.logback.core.Context", false, loader);
        Object configurator = joranClass.getConstructor().newInstance();
        Method setContext = joranClass.getMethod("setContext", contextType);
        setContext.invoke(configurator, context);
        Method doConfigure = joranClass.getMethod("doConfigure", File.class);
        doConfigure.invoke(configurator, file.toFile());
    }

    private static boolean contextHasErrors(Object context) {
        try {
            Object statusManager = invokeNoArg(context, "getStatusManager");
            if (statusManager == null) {
                return false;
            }
            Object statuses = invokeNoArg(statusManager, "getCopyOfStatusList");
            if (statuses instanceof Iterable<?> iterable) {
                for (Object status : iterable) {
                    if (status == null) {
                        continue;
                    }
                    Object level = invokeNoArg(status, "getLevel");
                    // ch.qos.logback.core.status.Status.ERROR == 2
                    if (level instanceof Integer value && value >= 2) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 状态无法读取时按无错误处理，仍有 safe configuration 标记兜底
        }
        return false;
    }

    private static boolean hasSafeConfiguration(Object context) {
        try {
            Method getObject = context.getClass().getMethod("getObject", String.class);
            return getObject.invoke(context, SAFE_JORAN_CONFIGURATION) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void stopContext(Object context) {
        try {
            Method stop = context.getClass().getMethod("stop");
            stop.invoke(context);
        } catch (Throwable ignored) {
            // 临时上下文清理失败不影响结果
        }
    }

    // ------------------------------------------------------------------
    // Log4j2
    // ------------------------------------------------------------------

    private static void refreshLog4j2(Path path) {
        if (!Files.isRegularFile(path)) {
            HotReloadLog.debug("[ecosystem] Log4j2 config does not exist, skipped: " + path);
            return;
        }
        Class<?> coreContextClass = loadClass(LOG4J2_CORE_CONTEXT_CLASS);
        if (coreContextClass == null) {
            HotReloadLog.debug("[ecosystem] Log4j2 core is not on the classpath, skipped reload: " + path);
            return;
        }
        try {
            ClassLoader loader = coreContextClass.getClassLoader();
            Class<?> logManagerClass = Class.forName("org.apache.logging.log4j.LogManager", false, loader);
            Method getContext = logManagerClass.getMethod("getContext", boolean.class);
            Object context = getContext.invoke(null, false);
            if (context == null || !coreContextClass.isInstance(context)) {
                HotReloadLog.debug("[ecosystem] Log4j2 LoggerContext not available, skipped reload: " + path);
                return;
            }
            boolean locationSet = false;
            try {
                Method setConfigLocation = coreContextClass.getMethod("setConfigLocation", URI.class);
                setConfigLocation.invoke(context, path.toUri());
                locationSet = true;
            } catch (NoSuchMethodException missing) {
                HotReloadLog.debug("[ecosystem] Log4j2 setConfigLocation unavailable, reconfigure in place");
            }
            try {
                Method reconfigure = coreContextClass.getMethod("reconfigure");
                reconfigure.invoke(context);
                HotReloadLog.info("[ecosystem] reloaded Log4j2 configuration: " + path);
            } catch (NoSuchMethodException missing) {
                if (locationSet) {
                    HotReloadLog.info("[ecosystem] Log4j2 configuration location updated: " + path);
                } else {
                    HotReloadLog.debug("[ecosystem] Log4j2 reconfigure unavailable, skipped reload: " + path);
                }
            }
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            HotReloadLog.warn("[ecosystem] failed to reload Log4j2 configuration " + path + ": " + cause, cause);
        }
    }

    // ------------------------------------------------------------------
    // 反射辅助
    // ------------------------------------------------------------------

    private static Object invokeNoArg(Object target, String name) throws Exception {
        Method method = target.getClass().getMethod(name);
        return method.invoke(target);
    }

    private static Class<?> loadClass(String name) {
        ClassLoader tccl = null;
        try {
            tccl = Thread.currentThread().getContextClassLoader();
        } catch (Throwable ignored) {
            // ignore
        }
        if (tccl != null) {
            try {
                return Class.forName(name, false, tccl);
            } catch (Throwable ignored) {
                // try next loader
            }
        }
        ClassLoader own = LoggingConfigRefresher.class.getClassLoader();
        if (own != null && own != tccl) {
            try {
                return Class.forName(name, false, own);
            } catch (Throwable ignored) {
                // try next loader
            }
        }
        try {
            return Class.forName(name, false, ClassLoader.getSystemClassLoader());
        } catch (Throwable ignored) {
            // try bootstrap loader
        }
        try {
            return Class.forName(name, false, null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Throwable unwrap(Throwable t) {
        Throwable current = t;
        while (current instanceof InvocationTargetException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
