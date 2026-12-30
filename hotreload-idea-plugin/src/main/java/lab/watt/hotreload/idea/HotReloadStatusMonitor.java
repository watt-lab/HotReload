package lab.watt.hotreload.idea;

import com.intellij.execution.ExecutionManager;
import com.intellij.notification.Notification;
import com.intellij.notification.NotificationType;
import com.intellij.notification.Notifications;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 轮询 agent 写出的状态文件，驱动状态栏展示与失败通知。
 */
public final class HotReloadStatusMonitor {

    private static final Logger LOG = Logger.getInstance(HotReloadStatusMonitor.class);

    public record Snapshot(long time, long seq, String status, String mode, String redefined,
                           String resources, String failed, String hints) {
        static final Snapshot EMPTY = new Snapshot(0L, -1L, "", "", "", "", "", "");
    }

    private final Project project;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "hotreload-status-poller");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean started = new AtomicBoolean();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final List<Snapshot> history = new CopyOnWriteArrayList<>();
    private volatile Snapshot snapshot = Snapshot.EMPTY;
    private long lastTime = -1L;
    private long lastSeq = -1L;
    private String lastFailedKey = "";

    public HotReloadStatusMonitor(Project project) {
        this.project = project;
    }

    public static HotReloadStatusMonitor getInstance(Project project) {
        return project.getService(HotReloadStatusMonitor.class);
    }

    public void start() {
        if (!isEnabled()) {
            return;
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        scheduler.scheduleWithFixedDelay(this::poll, 600, 800, TimeUnit.MILLISECONDS);
        try {
            project.getMessageBus().connect(project)
                    .subscribe(ExecutionManager.EXECUTION_TOPIC, new HotReloadAttachListener(project));
        } catch (Throwable t) {
            LOG.warn("HotReload cannot subscribe execution listener: " + t, t);
        }
        poll();
    }

    public Snapshot snapshot() {
        return snapshot;
    }

    public List<Snapshot> history() {
        return List.copyOf(history);
    }

    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    public void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    /**
     * 设置开关变化后主动通知 UI 刷新禁用/启用状态。
     */
    void settingsChanged() {
        notifyListeners();
    }

    private void poll() {
        if (!isEnabled()) {
            return;
        }
        try {
            Path file = HotReloadPaths.statusFile(project);
            if (!Files.isRegularFile(file)) {
                return;
            }
            Properties properties = new Properties();
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
            long time = parseLong(properties.getProperty("time"), 0L);
            long seq = parseLong(properties.getProperty("seq"), 0L);
            if (time == lastTime && seq == lastSeq) {
                return;
            }
            lastTime = time;
            lastSeq = seq;
            Snapshot next = new Snapshot(time, seq,
                    properties.getProperty("status", ""),
                    properties.getProperty("mode", ""),
                    properties.getProperty("redefined", ""),
                    properties.getProperty("resources", ""),
                    properties.getProperty("failed", ""),
                    properties.getProperty("hints", ""));
            snapshot = next;
            history.add(next);
            if (history.size() > 200) {
                history.remove(0);
            }
            notifyListeners();
            if ("failed".equals(next.status())) {
                String key = next.time() + "|" + next.failed();
                if (!key.equals(lastFailedKey)) {
                    lastFailedKey = key;
                    notifyFailure(next);
                }
            }
        } catch (Throwable t) {
            LOG.debug("HotReload status poll failed: " + t);
        }
    }

    private void notifyListeners() {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (Throwable t) {
                LOG.debug("HotReload status listener failed: " + t);
            }
        }
    }

    private void notifyFailure(Snapshot s) {
        if (!isEnabled()) {
            return;
        }
        try {
            StringBuilder content = new StringBuilder();
            content.append("<b>失败：</b>").append(escape(s.failed()));
            if (!s.hints().isBlank()) {
                content.append("<br><b>建议：</b>").append(escape(s.hints()));
            }
            Notification notification = new Notification("HotReload", "HotReload 热重载失败",
                    content.toString(), NotificationType.WARNING);
            Notifications.Bus.notify(notification, project);
        } catch (Throwable t) {
            LOG.warn("HotReload cannot show notification: " + t, t);
        }
    }

    private static boolean isEnabled() {
        try {
            HotReloadSettings settings = HotReloadSettings.getInstance();
            return settings != null && settings.isEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    private static long parseLong(String value, long fallback) {
        try {
            return Long.parseLong(value.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    static String escape(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
