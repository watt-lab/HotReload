package lab.watt.hotreload.idea;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ModuleRootManager;
import com.intellij.openapi.vfs.VirtualFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 新增依赖联动：保存 {@code pom.xml} / {@code build.gradle} / {@code build.gradle.kts} 后延迟约 1.8 秒
 * （等待外部 Maven/Gradle sync 更新 IDEA 项目模型），收集项目所有模块当前解析到的依赖 jar，
 * 与 {@code <depsDir>/hotreload-deps.txt} 已有清单对比，只把新增 jar 路径追加写回清单；
 * 运行中的 HotReload agent 的 deps watcher 检测到清单变化后把这些 jar 追加到 system class loader 搜索路径。
 *
 * <p>首次没有旧清单时把当前全部依赖 jar 作为基线写入（注释见 {@link #sync(Project)}）；
 * 依赖移除时不会从清单删除旧条目（agent 无法从 system class loader 撤销已追加的 jar）。
 */
final class HotReloadDependencySync {

    private static final Logger LOG = Logger.getInstance(HotReloadDependencySync.class);

    /**
     * 保存构建文件后的延迟触发时间（毫秒）：等待外部 Maven/Gradle sync 完成并刷新项目模型。
     */
    static final long SYNC_DELAY_MILLIS = 1800L;

    private static final Set<String> BUILD_FILE_NAMES = Set.of("pom.xml", "build.gradle", "build.gradle.kts");

    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "hotreload-dependency-sync");
        thread.setDaemon(true);
        return thread;
    });

    private static final ConcurrentHashMap<Project, ScheduledFuture<?>> PENDING = new ConcurrentHashMap<>();
    private static final Object MANIFEST_LOCK = new Object();

    private HotReloadDependencySync() {
    }

    /**
     * 判断保存的文件是否是依赖构建文件（{@code pom.xml} / {@code build.gradle} / {@code build.gradle.kts}）。
     */
    static boolean isBuildFile(VirtualFile file) {
        if (file == null) {
            return false;
        }
        String name = file.getName();
        if (name == null) {
            return false;
        }
        return BUILD_FILE_NAMES.contains(name) || BUILD_FILE_NAMES.contains(name.toLowerCase(Locale.ROOT));
    }

    /**
     * 安排一次延迟依赖同步；同一项目连续保存会取消之前的待执行任务（防抖），只保留最后一次。
     */
    static void schedule(Project project) {
        if (project == null || project.isDisposed()) {
            return;
        }
        try {
            AtomicReference<ScheduledFuture<?>> holder = new AtomicReference<>();
            ScheduledFuture<?> future = SCHEDULER.schedule(() -> {
                PENDING.remove(project, holder.get());
                try {
                    ApplicationManager.getApplication().executeOnPooledThread(() -> sync(project));
                } catch (Throwable t) {
                    LOG.warn("HotReload dependency sync cannot schedule on pooled thread: " + t, t);
                }
            }, SYNC_DELAY_MILLIS, TimeUnit.MILLISECONDS);
            holder.set(future);
            ScheduledFuture<?> previous = PENDING.put(project, future);
            if (previous != null) {
                previous.cancel(false);
            }
        } catch (Throwable t) {
            LOG.warn("HotReload dependency sync scheduling failed: " + t, t);
        }
    }

    private static void sync(Project project) {
        if (project == null || project.isDisposed() || !project.isInitialized()) {
            return;
        }
        try {
            HotReloadSettings settings = HotReloadSettings.getInstance();
            if (settings == null || !settings.isEnabled()) {
                return;
            }
        } catch (Throwable t) {
            LOG.debug("HotReload dependency sync cannot read settings: " + t);
            return;
        }
        Path depsDir;
        try {
            depsDir = HotReloadPaths.depsDir(project).toAbsolutePath().normalize();
            Files.createDirectories(depsDir);
        } catch (Throwable t) {
            LOG.warn("HotReload dependency sync cannot create deps dir: " + t, t);
            return;
        }
        List<Path> jars;
        try {
            jars = ReadAction.computeBlocking(() -> collectDependencyJars(project));
            if (jars == null) {
                jars = List.of();
            }
        } catch (Throwable t) {
            LOG.warn("HotReload dependency sync cannot collect project library jars: " + t, t);
            return;
        }
        if (jars.isEmpty()) {
            LOG.debug("HotReload dependency sync found no dependency jars, skip manifest update");
            return;
        }
        Path manifest = depsDir.resolve(HotReloadDepsManifest.FILE_NAME);
        try {
            synchronized (MANIFEST_LOCK) {
                boolean existed = Files.isRegularFile(manifest);
                String existingText = existed ? Files.readString(manifest, StandardCharsets.UTF_8) : "";
                // 首次没有旧清单时把当前解析到的全部 jar 作为基线写入：agent 按规范化路径幂等追加，
                // 已有依赖重复追加无害，也能补齐启动时未出现在 classpath 中的依赖；之后只追加新增 jar。
                HotReloadDepsManifest.MergeResult merged = HotReloadDepsManifest.merge(existingText, jars);
                if (!merged.changed()) {
                    LOG.debug("HotReload dependency manifest unchanged: " + manifest);
                    return;
                }
                writeAtomically(manifest, merged.content());
                LOG.info("HotReload dependency manifest updated (" + merged.added().size()
                        + (existed ? " new" : " baseline") + " jar(s)): " + manifest);
            }
        } catch (Throwable t) {
            LOG.warn("HotReload dependency manifest update failed: " + manifest + ": " + t, t);
        }
    }

    /**
     * 收集项目所有模块类路径上的依赖库 jar（不含 SDK、模块自身输出与源码），需在 ReadAction 中调用。
     */
    private static List<Path> collectDependencyJars(Project project) {
        List<Path> jars = new ArrayList<>();
        if (project == null || project.isDisposed()) {
            return jars;
        }
        Module[] modules = ModuleManager.getInstance(project).getModules();
        if (modules == null) {
            return jars;
        }
        for (Module module : modules) {
            if (module == null || module.isDisposed()) {
                continue;
            }
            VirtualFile[] roots;
            try {
                // librariesOnly：只取库依赖（排除 JDK 与模块输出）；recursively：包含传递模块依赖的库
                roots = ModuleRootManager.getInstance(module).orderEntries()
                        .librariesOnly().recursively().getClassesRoots();
            } catch (Throwable t) {
                LOG.debug("HotReload dependency sync cannot enumerate module " + module.getName() + ": " + t);
                continue;
            }
            if (roots == null) {
                continue;
            }
            for (VirtualFile root : roots) {
                try {
                    if (root == null || !root.isValid() || root.isDirectory()) {
                        continue;
                    }
                    Path path = root.toNioPath();
                    if (HotReloadDepsManifest.isJarPath(path)) {
                        jars.add(path);
                    }
                } catch (Throwable t) {
                    LOG.debug("HotReload dependency sync skip non-local or invalid library root: " + t);
                }
            }
        }
        return jars;
    }

    /**
     * 先写同目录临时文件再原子替换，避免 agent 读到半截清单。
     */
    private static void writeAtomically(Path manifest, String content) throws IOException {
        Path dir = manifest.getParent();
        if (dir != null) {
            Files.createDirectories(dir);
        }
        Path temp = Files.createTempFile(dir, "hotreload-deps-", ".tmp");
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(temp, manifest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, manifest, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // ignore
            }
        }
    }
}
