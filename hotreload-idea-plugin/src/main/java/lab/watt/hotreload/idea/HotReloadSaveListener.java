package lab.watt.hotreload.idea;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.compiler.CompilerPaths;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileDocumentManagerListener;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.roots.CompilerModuleExtension;
import com.intellij.openapi.roots.ContentEntry;
import com.intellij.openapi.roots.ModuleRootManager;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.roots.ProjectRootManager;
import com.intellij.openapi.roots.SourceFolder;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.CommonClassNames;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiField;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiJavaFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiModifier;
import com.intellij.psi.PsiPrimitiveType;
import com.intellij.psi.PsiReference;
import com.intellij.psi.PsiType;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.searches.ReferencesSearch;
import com.intellij.task.ProjectTaskManager;
import com.intellij.util.Query;
import org.jetbrains.concurrency.Promise;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 保存 Java 源码时自动触发增量编译；保存资源文件（yml / properties / xml 等）时自动同步到模块输出目录。
 * 两者都会让运行中的 agent 检测到变化并热重载。
 */
public final class HotReloadSaveListener implements FileDocumentManagerListener {

    private static final Logger LOG = Logger.getInstance(HotReloadSaveListener.class);
    static final Set<String> RESOURCE_EXTENSIONS = Set.of(
            "properties", "yml", "yaml", "xml", "sql", "json", "txt", "ftl", "html", "htm", "js", "css");
    private static final int COMPILE_TIMEOUT_SECONDS = 120;

    @Override
    public void afterDocumentSaved(Document document) {
        try {
            HotReloadSettings settings = HotReloadSettings.getInstance();
            if (settings == null || !settings.isEnabled()) {
                return;
            }
            VirtualFile file = FileDocumentManager.getInstance().getFile(document);
            if (file == null || !file.isValid()) {
                return;
            }
            String extension = file.getExtension() == null ? "" : file.getExtension().toLowerCase(Locale.ROOT);
            boolean java = "java".equals(extension);
            boolean resource = !java && RESOURCE_EXTENSIONS.contains(extension);
            boolean buildFile = HotReloadDependencySync.isBuildFile(file);
            if (!java && !resource && !buildFile) {
                return;
            }
            for (Project project : ProjectManager.getInstance().getOpenProjects()) {
                if (project.isDisposed() || !project.isInitialized()) {
                    continue;
                }
                ProjectFileIndex index = ProjectRootManager.getInstance(project).getFileIndex();
                if (buildFile && isInContent(index, file)) {
                    // 保存 pom.xml / build.gradle(.kts) 后延迟收集依赖 jar 并追加到 deps 清单
                    HotReloadDependencySync.schedule(project);
                }
                if (java) {
                    if (!settings.isCompileOnSave()) {
                        continue;
                    }
                    if (index.isInSource(file)) {
                        HotReloadStatusMonitor.getInstance(project).start();
                        triggerCompile(project, file);
                        return;
                    }
                } else {
                    Module module = index.getModuleForFile(file);
                    if (module == null) {
                        continue;
                    }
                    if (syncResource(module, index, file)) {
                        HotReloadStatusMonitor.getInstance(project).start();
                        return;
                    }
                }
            }
        } catch (Throwable t) {
            LOG.warn("HotReload compile-on-save failed: " + t, t);
        }
    }

    private static boolean isInContent(ProjectFileIndex index, VirtualFile file) {
        try {
            return index != null && file != null && index.isInContent(file);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 把源码根下的资源文件复制到模块对应的输出目录（测试源码同步到测试输出目录）。
     */
    static boolean syncResource(Module module, ProjectFileIndex index, VirtualFile file) {
        try {
            VirtualFile sourceRoot = index.getSourceRootForFile(file);
            if (sourceRoot == null) {
                return false;
            }
            return syncResource(module, sourceRoot, file);
        } catch (Throwable t) {
            LOG.warn("HotReload resource sync failed for " + file.getPath() + ": " + t, t);
            return false;
        }
    }

    static boolean syncResource(Module module, VirtualFile sourceRoot, VirtualFile file) {
        try {
            if (sourceRoot == null || file == null) {
                return false;
            }
            boolean test = isTestSource(module, sourceRoot);
            CompilerModuleExtension extension = CompilerModuleExtension.getInstance(module);
            VirtualFile output = extension == null ? null
                    : (test ? extension.getCompilerOutputPathForTests() : extension.getCompilerOutputPath());
            Path outputDir;
            if (output != null) {
                outputDir = output.toNioPath();
            } else {
                String path = CompilerPaths.getModuleOutputPath(module, test);
                if (path == null) {
                    return false;
                }
                outputDir = Path.of(path);
            }
            Path source = file.toNioPath();
            Path root = sourceRoot.toNioPath();
            if (!source.startsWith(root)) {
                return false;
            }
            Path target = outputDir.resolve(root.relativize(source));
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(target, file.contentsToByteArray());
            LOG.info("HotReload resource synced: " + source + " -> " + target);
            return true;
        } catch (Throwable t) {
            LOG.warn("HotReload resource sync failed for " + file.getPath() + ": " + t, t);
            return false;
        }
    }

    private static boolean isTestSource(Module module, VirtualFile sourceRoot) {
        try {
            for (ContentEntry entry : ModuleRootManager.getInstance(module).getContentEntries()) {
                for (SourceFolder folder : entry.getSourceFolders()) {
                    if (sourceRoot.equals(folder.getFile())) {
                        return folder.isTestSource();
                    }
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return false;
    }

    private static void triggerCompile(Project project, VirtualFile file) {
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                ProjectTaskManager taskManager = ProjectTaskManager.getInstance(project);
                // 先等待常规编译完成，再串行触发引用方编译，避免两次编译并发竞态。
                ProjectTaskManager.Result first = awaitCompile(taskManager.compile(file), "compile " + file.getName());
                if (first == null) {
                    LOG.warn("HotReload: initial compile did not complete; skip constant recompile");
                    return;
                }
                HotReloadSettings settings = HotReloadSettings.getInstance();
                if (settings == null || !settings.isRecompileConstants()) {
                    return;
                }
                List<VirtualFile> referencing = findReferencingFiles(project, file);
                if (referencing.isEmpty()) {
                    return;
                }
                LOG.info("HotReload: recompiling " + referencing.size()
                        + " file(s) referencing compile-time constants in " + file.getName());
                compileFiles(project, referencing);
            } catch (Throwable t) {
                LOG.warn("HotReload compile request failed: " + t, t);
            }
        });
    }

    /**
     * 编译给定源码文件并等待编译任务完成；供保存联动编译与手动重载复用（调用方应在后台线程执行）。
     *
     * @return 编译完成且无错误时为 true；超时、异常或存在编译错误时为 false
     */
    static boolean compileFiles(Project project, Collection<VirtualFile> files) {
        if (project == null || files == null || files.isEmpty()) {
            return true;
        }
        try {
            ProjectTaskManager taskManager = ProjectTaskManager.getInstance(project);
            Promise<ProjectTaskManager.Result> promise =
                    taskManager.compile(files.toArray(new VirtualFile[0]));
            ProjectTaskManager.Result result = awaitCompile(promise, "compile " + files.size() + " file(s)");
            return result != null && !result.hasErrors();
        } catch (Throwable t) {
            LOG.warn("HotReload compile request failed: " + t, t);
            return false;
        }
    }

    private static ProjectTaskManager.Result awaitCompile(Promise<ProjectTaskManager.Result> promise, String label) {
        if (promise == null) {
            return null;
        }
        try {
            ProjectTaskManager.Result result = promise.blockingGet(COMPILE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (result != null && result.hasErrors()) {
                LOG.info("HotReload " + label + " finished with compile errors");
            }
            return result;
        } catch (TimeoutException e) {
            LOG.warn("HotReload " + label + " timed out after " + COMPILE_TIMEOUT_SECONDS + "s", e);
            return null;
        } catch (ExecutionException e) {
            LOG.warn("HotReload " + label + " failed: " + e.getCause(), e);
            return null;
        } catch (Throwable t) {
            LOG.warn("HotReload " + label + " failed: " + t, t);
            return null;
        }
    }

    /**
     * 使用 PSI 引用搜索找出真正引用了该文件里编译期常量（static final 原始类型/字符串）的其它 Java 源文件。
     * 编译期常量会被内联到使用方，修改常量后必须联动重编译引用方；仅匹配语法树引用，注释/字符串或同名常量不会误命中。
     */
    private static List<VirtualFile> findReferencingFiles(Project project, VirtualFile sourceFile) {
        try {
            List<VirtualFile> referencing = ReadAction.computeBlocking(
                    () -> collectReferencingFiles(project, sourceFile));
            return referencing == null ? List.of() : referencing;
        } catch (Throwable t) {
            LOG.warn("HotReload: PSI constant reference search failed for "
                    + sourceFile.getName() + ": " + t, t);
            return List.of();
        }
    }

    private static List<VirtualFile> collectReferencingFiles(Project project, VirtualFile sourceFile) {
        // IDEA 2026.1.1 的 PsiManager 使用 findFile(VirtualFile)（部分版本为 findPsiFile）
        PsiFile psiFile = PsiManager.getInstance(project).findFile(sourceFile);
        if (!(psiFile instanceof PsiJavaFile javaFile)) {
            return List.of();
        }
        List<PsiField> constants = new ArrayList<>();
        for (PsiClass psiClass : javaFile.getClasses()) {
            collectConstantFields(psiClass, constants);
        }
        if (constants.isEmpty()) {
            return List.of();
        }
        Set<VirtualFile> referencing = new LinkedHashSet<>();
        GlobalSearchScope scope = GlobalSearchScope.projectScope(project);
        for (PsiField field : constants) {
            Query<PsiReference> query = ReferencesSearch.search(field, scope, false);
            for (PsiReference reference : query.findAll()) {
                PsiElement element = reference == null ? null : reference.getElement();
                if (element == null) {
                    continue;
                }
                PsiFile containing = element.getContainingFile();
                if (containing == null) {
                    continue;
                }
                VirtualFile target = containing.getVirtualFile();
                if (target == null || !target.isValid() || target.equals(sourceFile)) {
                    continue;
                }
                String extension = target.getExtension();
                if (extension == null || !"java".equalsIgnoreCase(extension)) {
                    continue;
                }
                referencing.add(target);
            }
        }
        return new ArrayList<>(referencing);
    }

    private static void collectConstantFields(PsiClass psiClass, List<PsiField> out) {
        if (psiClass == null) {
            return;
        }
        for (PsiField field : psiClass.getFields()) {
            if (isCompileTimeConstant(field)) {
                out.add(field);
            }
        }
        for (PsiClass inner : psiClass.getInnerClasses()) {
            collectConstantFields(inner, out);
        }
    }

    private static boolean isCompileTimeConstant(PsiField field) {
        if (field == null) {
            return false;
        }
        if (!field.hasModifierProperty(PsiModifier.STATIC) || !field.hasModifierProperty(PsiModifier.FINAL)) {
            return false;
        }
        if (!field.hasInitializer() || field.getInitializer() == null) {
            return false;
        }
        PsiType type = field.getType();
        if (type == null) {
            return false;
        }
        boolean constantType = type instanceof PsiPrimitiveType
                || type.equalsToText(CommonClassNames.JAVA_LANG_STRING);
        if (!constantType) {
            return false;
        }
        return field.computeConstantValue() != null;
    }
}
