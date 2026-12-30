package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 危险结构变更安全门（保守 fail-closed）。
 *
 * <p>在把新字节提交给 JVM 之前做三项保守检查：</p>
 * <ul>
 *   <li>删除/修改签名的字段或方法：扫描本批之外已加载类的类文件常量池/指令引用
 *       （Fieldref/Methodref 及 invokedynamic/LDC 中的方法句柄），若仍有外部读者则拒绝该类的重定义；</li>
 *   <li>父类实例字段增删：若堆上存在已加载子类（含非本批子类），拒绝该父类重定义，
 *       避免已存在子类实例的字段布局错位；仅改方法体、静态字段或新增方法不触发；</li>
 *   <li>匿名/合成类成员 schema 变化：字段或方法签名集合发生变化时拒绝并提示重启
 *       （匿名类漂移迁移后的字节结构应与旧匿名类一致，不会触发）。</li>
 * </ul>
 *
 * <p>纯逻辑工具：不调用 Instrumentation 的修改能力，只通过类加载器资源读取外部类字节并缓存。</p>
 */
final class StructuralChangeSafetyGate {

    private static final String RESTART_SUFFIX = "，已跳过该类的重定义，请重启应用";

    private final Class<?>[] allLoaded;
    private final Set<String> excludedExact = new HashSet<>();
    private final Set<String> relatedHosts = new HashSet<>();
    private final Map<Class<?>, ReferenceIndex> referenceCache = new HashMap<>();

    StructuralChangeSafetyGate(Collection<String> batchTargetNames, Class<?>[] allLoaded) {
        this.allLoaded = allLoaded == null ? new Class<?>[0] : allLoaded;
        Set<String> targets = batchTargetNames == null ? Set.of() : new HashSet<>(batchTargetNames);
        excludedExact.addAll(targets);
        for (String target : targets) {
            if (AnonymousClassDriftResolver.isAnonymousLike(target)) {
                String host = AnonymousClassDriftResolver.hostNameOf(target);
                if (host != null) {
                    excludedExact.add(host);
                    relatedHosts.add(host);
                }
            } else {
                relatedHosts.add(target);
            }
        }
    }

    /**
     * 安全门判定结果。
     */
    static final class Decision {
        private final boolean allowed;
        private final String hint;

        private Decision(boolean allowed, String hint) {
            this.allowed = allowed;
            this.hint = hint;
        }

        static Decision allow() {
            return new Decision(true, null);
        }

        static Decision reject(String hint) {
            return new Decision(false, hint);
        }

        boolean allowed() {
            return allowed;
        }

        String hint() {
            return hint;
        }
    }

    /**
     * 检查某个待重定义类；返回拒绝时包含带“重启”的可读提示。
     */
    Decision check(String className, List<Class<?>> oldClasses, byte[] newBytes) {
        if (className == null || oldClasses == null || oldClasses.isEmpty() || newBytes == null) {
            return Decision.allow();
        }
        AnonymousClassDriftResolver.ClassStructure oldStructure = consistentSnapshot(oldClasses);
        if (oldStructure == null) {
            return Decision.reject(className + ": 无法分析旧类结构，保守跳过本次重定义" + RESTART_SUFFIX);
        }
        AnonymousClassDriftResolver.ClassStructure newStructure = AnonymousClassDriftResolver.parse(newBytes);
        if (newStructure == null) {
            return Decision.reject(className + ": 无法解析新字节码结构，保守跳过本次重定义" + RESTART_SUFFIX);
        }

        MemberDiff diff = MemberDiff.between(oldStructure, newStructure);

        // 1) 删除/修改签名的成员：检查本批之外已加载类是否仍引用
        if (!diff.deletedFields.isEmpty() || !diff.deletedMethods.isEmpty()) {
            String reader = findExternalReader(className, diff);
            if (reader != null) {
                String hint = className + ": 删除了被已加载类 " + reader + " 引用的成员 "
                        + describeDeleted(diff) + RESTART_SUFFIX;
                HotReloadLog.warn("structural change rejected for " + className
                        + ": member still referenced by loaded class " + reader);
                return Decision.reject(hint);
            }
        }

        // 2) 父类实例字段增删且存在已加载子类
        Class<?> oldClass = oldClasses.get(0);
        if (!diff.oldInstanceFields.equals(diff.newInstanceFields)) {
            String subclass = findLoadedSubclass(oldClass, className);
            if (subclass != null) {
                String hint = className + ": 增删了实例字段但堆上仍存在已加载子类 " + subclass
                        + "，父类布局变更无法安全热替换" + RESTART_SUFFIX;
                HotReloadLog.warn("superclass layout change rejected for " + className
                        + ": loaded subclass " + subclass);
                return Decision.reject(hint);
            }
        }

        // 3) 匿名/合成类成员 schema 变化：保守拒绝
        if (isAnonymousOrSynthetic(className, oldClass, newBytes)) {
            boolean fieldsChanged = !new HashSet<>(oldStructure.fields()).equals(new HashSet<>(newStructure.fields()));
            boolean methodsChanged = !new HashSet<>(oldStructure.methods()).equals(new HashSet<>(newStructure.methods()));
            if (fieldsChanged || methodsChanged) {
                String hint = className + ": 匿名/合成类成员结构发生变化，无法安全热替换" + RESTART_SUFFIX;
                HotReloadLog.warn("anonymous/synthetic class schema change rejected for " + className);
                return Decision.reject(hint);
            }
        }
        return Decision.allow();
    }

    // ------------------------------------------------------------------
    // 结构差异与外部引用扫描
    // ------------------------------------------------------------------

    private static AnonymousClassDriftResolver.ClassStructure consistentSnapshot(List<Class<?>> classes) {
        AnonymousClassDriftResolver.ClassStructure structure =
                AnonymousClassDriftResolver.snapshot(classes.get(0));
        if (structure == null) {
            return null;
        }
        for (int i = 1; i < classes.size(); i++) {
            AnonymousClassDriftResolver.ClassStructure other =
                    AnonymousClassDriftResolver.snapshot(classes.get(i));
            if (other == null || !structure.equals(other)) {
                return null;
            }
        }
        return structure;
    }

    private String findExternalReader(String className, MemberDiff diff) {
        String targetInternal = className.replace('.', '/');
        for (Class<?> loaded : allLoaded) {
            if (loaded == null) {
                continue;
            }
            String loadedName;
            try {
                loadedName = loaded.getName();
            } catch (Throwable t) {
                continue;
            }
            if (isBatchRelated(loadedName)) {
                continue;
            }
            ReferenceIndex index = referenceIndex(loaded);
            if (index == null) {
                continue;
            }
            for (MemberKey field : diff.deletedFields) {
                if (index.fieldRefs.contains(refKey(targetInternal, field.name, field.desc))) {
                    return loadedName;
                }
            }
            for (MemberKey method : diff.deletedMethods) {
                if (index.methodRefs.contains(refKey(targetInternal, method.name, method.desc))) {
                    return loadedName;
                }
            }
        }
        return null;
    }

    private boolean isBatchRelated(String className) {
        if (excludedExact.contains(className)) {
            return true;
        }
        String host = AnonymousClassDriftResolver.hostNameOf(className);
        return host != null && relatedHosts.contains(host);
    }

    private ReferenceIndex referenceIndex(Class<?> cls) {
        if (referenceCache.containsKey(cls)) {
            return referenceCache.get(cls);
        }
        ReferenceIndex index = ReferenceIndex.EMPTY;
        try {
            byte[] bytes = readLoadedClassBytes(cls);
            if (bytes != null) {
                index = ReferenceIndex.scan(bytes);
            }
        } catch (Throwable t) {
            HotReloadLog.debug("cannot scan references of loaded class " + safeName(cls) + ": " + t);
        }
        referenceCache.put(cls, index);
        return index;
    }

    private static byte[] readLoadedClassBytes(Class<?> cls) {
        ClassLoader loader = cls.getClassLoader();
        if (loader == null) {
            return null;
        }
        String name = cls.getName();
        if (isStandardLibraryClass(name)) {
            return null;
        }
        try (InputStream in = loader.getResourceAsStream(name.replace('.', '/') + ".class")) {
            if (in == null) {
                return null;
            }
            return in.readAllBytes();
        } catch (Throwable t) {
            // 忽略 ClassCircularityError、IOException、SecurityException 等
            return null;
        }
    }

    private static boolean isStandardLibraryClass(String name) {
        return name.startsWith("java.") || name.startsWith("javax.")
                || name.startsWith("jdk.") || name.startsWith("sun.")
                || name.startsWith("com.sun.");
    }

    private String findLoadedSubclass(Class<?> targetClass, String targetName) {
        for (Class<?> loaded : allLoaded) {
            if (loaded == null || loaded == targetClass) {
                continue;
            }
            try {
                if (loaded.isPrimitive() || loaded.isArray() || loaded.getName().equals(targetName)) {
                    continue;
                }
                if (targetClass.isAssignableFrom(loaded)) {
                    return loaded.getName();
                }
            } catch (Throwable ignored) {
                // 忽略个别类反射异常
            }
        }
        return null;
    }

    private static boolean isAnonymousOrSynthetic(String className, Class<?> oldClass, byte[] newBytes) {
        if (AnonymousClassDriftResolver.isAnonymousLike(className)) {
            return true;
        }
        try {
            if (oldClass.isAnonymousClass() || oldClass.isSynthetic()) {
                return true;
            }
        } catch (Throwable ignored) {
            // ignore
        }
        try {
            int access = new ClassReader(newBytes).getAccess();
            return (access & Opcodes.ACC_SYNTHETIC) != 0;
        } catch (Throwable t) {
            return true;
        }
    }

    private static String describeDeleted(MemberDiff diff) {
        List<String> parts = new ArrayList<>();
        for (MemberKey field : diff.deletedFields) {
            parts.add("字段 " + field.name + ":" + field.desc);
        }
        for (MemberKey method : diff.deletedMethods) {
            parts.add("方法 " + method.name + method.desc);
        }
        if (parts.size() > 4) {
            return String.join(", ", parts.subList(0, 4)) + " 等 " + parts.size() + " 个";
        }
        return String.join(", ", parts);
    }

    private static String safeName(Class<?> cls) {
        try {
            return cls.getName();
        } catch (Throwable t) {
            return String.valueOf(cls);
        }
    }

    // ------------------------------------------------------------------
    // 成员 key 解析
    // ------------------------------------------------------------------

    private static final class MemberKey {
        private final String name;
        private final String desc;

        private MemberKey(String name, String desc) {
            this.name = name;
            this.desc = desc;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof MemberKey that)) {
                return false;
            }
            return name.equals(that.name) && desc.equals(that.desc);
        }

        @Override
        public int hashCode() {
            return 31 * name.hashCode() + desc.hashCode();
        }
    }

    private static final class MemberDiff {
        private final Set<MemberKey> deletedFields = new LinkedHashSet<>();
        private final Set<MemberKey> deletedMethods = new LinkedHashSet<>();
        private final Set<String> oldInstanceFields = new HashSet<>();
        private final Set<String> newInstanceFields = new HashSet<>();

        static MemberDiff between(AnonymousClassDriftResolver.ClassStructure oldStructure,
                                  AnonymousClassDriftResolver.ClassStructure newStructure) {
            MemberDiff diff = new MemberDiff();
            Map<MemberKey, Boolean> oldFields = new LinkedHashMap<>();
            Map<MemberKey, Boolean> newFields = new LinkedHashMap<>();
            for (String entry : oldStructure.fields()) {
                FieldInfo info = parseField(entry);
                if (info != null) {
                    oldFields.put(new MemberKey(info.name(), info.desc()), info.isStatic());
                    if (!info.isStatic()) {
                        diff.oldInstanceFields.add(info.name() + ":" + info.desc());
                    }
                }
            }
            for (String entry : newStructure.fields()) {
                FieldInfo info = parseField(entry);
                if (info != null) {
                    newFields.put(new MemberKey(info.name(), info.desc()), info.isStatic());
                    if (!info.isStatic()) {
                        diff.newInstanceFields.add(info.name() + ":" + info.desc());
                    }
                }
            }
            for (MemberKey key : oldFields.keySet()) {
                if (!newFields.containsKey(key)) {
                    diff.deletedFields.add(key);
                }
            }

            Map<MemberKey, Boolean> oldMethods = new LinkedHashMap<>();
            Map<MemberKey, Boolean> newMethods = new LinkedHashMap<>();
            for (String entry : oldStructure.methods()) {
                MethodInfo info = parseMethod(entry);
                if (info != null) {
                    oldMethods.put(new MemberKey(info.name(), info.desc()), info.isStatic());
                }
            }
            for (String entry : newStructure.methods()) {
                MethodInfo info = parseMethod(entry);
                if (info != null) {
                    newMethods.put(new MemberKey(info.name(), info.desc()), info.isStatic());
                }
            }
            for (MemberKey key : oldMethods.keySet()) {
                if (!newMethods.containsKey(key)) {
                    diff.deletedMethods.add(key);
                }
            }
            return diff;
        }
    }

    private record FieldInfo(String name, String desc, boolean isStatic) {
    }

    private record MethodInfo(String name, String desc, boolean isStatic) {
    }

    private static FieldInfo parseField(String entry) {
        if (entry == null) {
            return null;
        }
        boolean isStatic = entry.endsWith(":static");
        String raw = isStatic ? entry.substring(0, entry.length() - ":static".length()) : entry;
        int colon = raw.indexOf(':');
        if (colon <= 0 || colon == raw.length() - 1) {
            return null;
        }
        return new FieldInfo(raw.substring(0, colon), raw.substring(colon + 1), isStatic);
    }

    private static MethodInfo parseMethod(String entry) {
        if (entry == null) {
            return null;
        }
        boolean isStatic = entry.endsWith(":static");
        String raw = isStatic ? entry.substring(0, entry.length() - ":static".length()) : entry;
        int paren = raw.indexOf('(');
        if (paren <= 0) {
            return null;
        }
        return new MethodInfo(raw.substring(0, paren), raw.substring(paren), isStatic);
    }

    // ------------------------------------------------------------------
    // 外部类引用的常量池/指令扫描
    // ------------------------------------------------------------------

    private static String refKey(String owner, String name, String desc) {
        return owner + '\0' + name + '\0' + desc;
    }

    private static final class ReferenceIndex {
        private static final ReferenceIndex EMPTY = new ReferenceIndex(Set.of(), Set.of());

        private final Set<String> fieldRefs;
        private final Set<String> methodRefs;

        private ReferenceIndex(Set<String> fieldRefs, Set<String> methodRefs) {
            this.fieldRefs = fieldRefs;
            this.methodRefs = methodRefs;
        }

        static ReferenceIndex scan(byte[] bytes) {
            Set<String> fields = new HashSet<>();
            Set<String> methods = new HashSet<>();
            ClassReader reader = new ClassReader(bytes);
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                                 String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDesc) {
                            fields.add(refKey(owner, fieldName, fieldDesc));
                        }

                        @Override
                        public void visitMethodInsn(int opcode, String owner, String methodName, String methodDesc,
                                                    boolean isInterface) {
                            methods.add(refKey(owner, methodName, methodDesc));
                        }

                        @Override
                        public void visitInvokeDynamicInsn(String indyName, String indyDesc, Handle bsm,
                                                           Object... bsmArgs) {
                            inspectHandle(bsm, fields, methods);
                            if (bsmArgs != null) {
                                for (Object arg : bsmArgs) {
                                    inspectConstant(arg, fields, methods);
                                }
                            }
                        }

                        @Override
                        public void visitLdcInsn(Object value) {
                            inspectConstant(value, fields, methods);
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return new ReferenceIndex(fields, methods);
        }

        private static void inspectConstant(Object value, Set<String> fields, Set<String> methods) {
            if (value instanceof Handle handle) {
                inspectHandle(handle, fields, methods);
            } else if (value instanceof ConstantDynamic dynamic) {
                inspectHandle(dynamic.getBootstrapMethod(), fields, methods);
                for (int i = 0; i < dynamic.getBootstrapMethodArgumentCount(); i++) {
                    inspectConstant(dynamic.getBootstrapMethodArgument(i), fields, methods);
                }
            }
        }

        private static void inspectHandle(Handle handle, Set<String> fields, Set<String> methods) {
            if (handle == null) {
                return;
            }
            switch (handle.getTag()) {
                case Opcodes.H_GETFIELD:
                case Opcodes.H_GETSTATIC:
                case Opcodes.H_PUTFIELD:
                case Opcodes.H_PUTSTATIC:
                    fields.add(refKey(handle.getOwner(), handle.getName(), handle.getDesc()));
                    break;
                default:
                    methods.add(refKey(handle.getOwner(), handle.getName(), handle.getDesc()));
                    break;
            }
        }
    }
}
