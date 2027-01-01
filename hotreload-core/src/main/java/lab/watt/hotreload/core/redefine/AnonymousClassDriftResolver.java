package lab.watt.hotreload.core.redefine;

import lab.watt.hotreload.core.HotReloadLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 匿名内部类序号漂移（{@code Outer$1}/{@code Outer$2}…）的识别与兼容迁移规划。
 *
 * <p>javac 按匿名类在源码中的出现顺序命名，插入/删除匿名类后序号平移，新旧同名类结构不同。
 * 这里用「反射旧类结构快照」对比「磁盘新字节（ASM 解析）的结构」：</p>
 * <ul>
 *   <li>同名且结构一致 → 恒等映射，走正常重定义；</li>
 *   <li>同名结构不一致 → 在未占用的新匿名类里按结构找唯一匹配，得到
 *       旧匿名类名 → 新匿名类名（内容来源）的迁移映射；</li>
 *   <li>映射必须唯一且无歧义：匹配到多个新类、多个旧类争抢同一新类，或新类与旧类重名却没有迁移目标
 *       （例如在已有匿名类之前插入新匿名类，旧序号会被新类占用）时整组跳过并给出重启提示；</li>
 *   <li>旧匿名类被删除（找不到匹配）只跳过该旧类；新增匿名类（无旧类可映射）给出重启提示。</li>
 * </ul>
 *
 * <p>纯逻辑工具：不依赖 Instrumentation，输入是旧类反射快照与磁盘新字节，便于独立单测。</p>
 */
public final class AnonymousClassDriftResolver {

    private AnonymousClassDriftResolver() {
    }

    // ------------------------------------------------------------------
    // 名称判定
    // ------------------------------------------------------------------

    /**
     * 判断类名是否是匿名内部类形态：简单名以 {@code $<数字>} 结尾（如 {@code pkg.Outer$1}）。
     */
    public static boolean isAnonymousLike(String className) {
        if (className == null || className.isEmpty()) {
            return false;
        }
        String simpleName = simpleName(className);
        int dollar = simpleName.lastIndexOf('$');
        if (dollar <= 0 || dollar == simpleName.length() - 1) {
            return false;
        }
        for (int i = dollar + 1; i < simpleName.length(); i++) {
            if (!Character.isDigit(simpleName.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 返回匿名类的宿主类名（{@code pkg.Outer$1} → {@code pkg.Outer}）；不是匿名类形态时返回 null。
     */
    public static String hostNameOf(String className) {
        if (className == null || className.isEmpty()) {
            return null;
        }
        int dollar = className.lastIndexOf('$');
        if (dollar <= 0 || dollar == className.length() - 1) {
            return null;
        }
        for (int i = dollar + 1; i < className.length(); i++) {
            if (!Character.isDigit(className.charAt(i))) {
                return null;
            }
        }
        String host = className.substring(0, dollar);
        if (host.endsWith(".")) {
            return null;
        }
        return host;
    }

    private static String simpleName(String className) {
        int dot = className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
    }

    private static String internalName(String className) {
        return className.replace('.', '/');
    }

    // ------------------------------------------------------------------
    // 结构快照（反射旧类 / ASM 解析新字节）
    // ------------------------------------------------------------------

    /**
     * 从已加载类反射出结构快照（父类、直接接口、声明字段/方法签名）；读取失败返回 null。
     */
    public static ClassStructure snapshot(Class<?> cls) {
        if (cls == null) {
            return null;
        }
        try {
            Class<?> superClass = cls.getSuperclass();
            String superName = superClass == null ? null : internalName(superClass.getName());

            List<String> interfaces = new ArrayList<>();
            for (Class<?> itf : cls.getInterfaces()) {
                interfaces.add(internalName(itf.getName()));
            }
            Collections.sort(interfaces);

            List<String> fields = new ArrayList<>();
            for (Field field : cls.getDeclaredFields()) {
                fields.add(field.getName() + ":" + Type.getType(field.getType()).getDescriptor()
                        + (Modifier.isStatic(field.getModifiers()) ? ":static" : ""));
            }
            Collections.sort(fields);

            List<String> methods = new ArrayList<>();
            for (Method method : cls.getDeclaredMethods()) {
                methods.add(method.getName() + Type.getMethodDescriptor(method)
                        + (Modifier.isStatic(method.getModifiers()) ? ":static" : ""));
            }
            for (Constructor<?> constructor : cls.getDeclaredConstructors()) {
                methods.add("<init>" + Type.getConstructorDescriptor(constructor));
            }
            Collections.sort(methods);

            return new ClassStructure(superName, List.copyOf(interfaces), List.copyOf(fields), List.copyOf(methods));
        } catch (Throwable t) {
            HotReloadLog.debug("cannot snapshot class structure for " + cls.getName() + ": " + t);
            return null;
        }
    }

    /**
     * 用 ASM 解析磁盘新字节的结构快照；解析失败返回 null。
     */
    public static ClassStructure parse(byte[] classBytes) {
        if (classBytes == null) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classBytes);
            final String[] superName = new String[1];
            final List<String> interfaces = new ArrayList<>();
            final List<String> fields = new ArrayList<>();
            final List<String> methods = new ArrayList<>();
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String signature, String superNameValue,
                                  String[] interfaceNames) {
                    superName[0] = superNameValue;
                    if (interfaceNames != null) {
                        Collections.addAll(interfaces, interfaceNames);
                    }
                }

                @Override
                public FieldVisitor visitField(int access, String name, String descriptor, String signature,
                                               Object value) {
                    fields.add(name + ":" + descriptor
                            + ((access & Opcodes.ACC_STATIC) != 0 ? ":static" : ""));
                    return null;
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                                 String[] exceptions) {
                    if (!"<clinit>".equals(name)) {
                        methods.add(name + descriptor + ((access & Opcodes.ACC_STATIC) != 0 ? ":static" : ""));
                    }
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            Collections.sort(interfaces);
            Collections.sort(fields);
            Collections.sort(methods);
            return new ClassStructure(superName[0], List.copyOf(interfaces), List.copyOf(fields), List.copyOf(methods));
        } catch (Throwable t) {
            HotReloadLog.debug("cannot parse class structure: " + t);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 漂移规划
    // ------------------------------------------------------------------

    /**
     * 计算某个宿主类的匿名内部类漂移迁移计划。
     *
     * @param hostName      宿主类名（点分）
     * @param oldStructures 已加载旧匿名类名 → 反射结构快照（快照失败时 value 可为 null）
     * @param newClassBytes 磁盘新匿名类名 → 新字节
     * @return 迁移计划（永不返回 null）
     */
    public static DriftPlan plan(String hostName, Map<String, ClassStructure> oldStructures,
                                 Map<String, byte[]> newClassBytes) {
        Map<String, ClassStructure> olds = oldStructures == null ? Map.of() : oldStructures;
        Map<String, byte[]> news = newClassBytes == null ? Map.of() : newClassBytes;

        Set<String> oldNames = new TreeSet<>(olds.keySet());
        Set<String> newNames = new TreeSet<>(news.keySet());
        Map<String, ClassStructure> newStructures = new TreeMap<>();
        for (Map.Entry<String, byte[]> entry : news.entrySet()) {
            newStructures.put(entry.getKey(), parse(entry.getValue()));
        }

        List<String> hints = new ArrayList<>();
        Map<String, String> oldToNew = new LinkedHashMap<>();
        Set<String> claimedNew = new LinkedHashSet<>();

        // 1) 同名且结构一致：恒等映射（走现有正常路径）
        for (String oldName : oldNames) {
            ClassStructure oldStruct = olds.get(oldName);
            if (oldStruct != null && newNames.contains(oldName) && oldStruct.equals(newStructures.get(oldName))) {
                oldToNew.put(oldName, oldName);
                claimedNew.add(oldName);
            }
        }

        // 2) 同名不一致（或同名缺失）：在未占用的新匿名类中按结构找唯一匹配
        Map<String, List<String>> candidatesByOld = new LinkedHashMap<>();
        Set<String> unresolvedOlds = new LinkedHashSet<>();
        for (String oldName : oldNames) {
            if (oldToNew.containsKey(oldName)) {
                continue;
            }
            ClassStructure oldStruct = olds.get(oldName);
            if (oldStruct == null) {
                unresolvedOlds.add(oldName);
                continue;
            }
            List<String> candidates = new ArrayList<>();
            for (String newName : newNames) {
                if (claimedNew.contains(newName)) {
                    continue;
                }
                ClassStructure newStruct = newStructures.get(newName);
                if (newStruct != null && oldStruct.equals(newStruct)) {
                    candidates.add(newName);
                }
            }
            candidatesByOld.put(oldName, candidates);
        }

        Map<String, Integer> candidateUse = new HashMap<>();
        for (List<String> candidates : candidatesByOld.values()) {
            if (candidates.size() == 1) {
                candidateUse.merge(candidates.get(0), 1, Integer::sum);
            }
        }

        List<String> ambiguousReasons = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : candidatesByOld.entrySet()) {
            String oldName = entry.getKey();
            List<String> candidates = entry.getValue();
            if (candidates.isEmpty()) {
                unresolvedOlds.add(oldName);
            } else if (candidates.size() > 1) {
                ambiguousReasons.add(oldName + " 匹配到多个新匿名类: " + String.join(", ", candidates));
            } else {
                String newName = candidates.get(0);
                if (candidateUse.getOrDefault(newName, 0) > 1) {
                    ambiguousReasons.add(oldName + " 与其它旧匿名类竞争同一新匿名类 " + newName);
                } else {
                    oldToNew.put(oldName, newName);
                    claimedNew.add(newName);
                }
            }
        }

        // 3) 重名校验：新匿名类名与旧匿名类重名时，该名字必须正好是某个旧类的迁移目标；
        //    否则宿主字节码里对该名字的引用会落到内容不同的旧类上（典型：在已有匿名类之前插入新匿名类）。
        Set<String> imageNew = new LinkedHashSet<>(oldToNew.values());
        for (String newName : newNames) {
            if (oldNames.contains(newName) && !imageNew.contains(newName)) {
                ambiguousReasons.add("新匿名类 " + newName + " 与旧匿名类重名且没有迁移目标");
            }
        }

        // 4) 有歧义：整组跳过
        if (!ambiguousReasons.isEmpty()) {
            hints.add(hostName + ": 匿名内部类序号漂移无法唯一映射，已跳过该组（宿主类与匿名类均不重定义），"
                    + "请重启应用；原因: " + String.join("; ", ambiguousReasons));
            // schema 漂移（同名新匿名类结构不一致且无迁移目标）：旧类无法迁移且同名新类存在。
            // 保留这些旧/新匿名类名（addedNewNames 取同名新类），供引擎判定宿主同原子组必须中止（fail-closed）。
            // 纯歧义序号漂移（旧类已迁移到其它新类）不在此列。
            Set<String> schemaDriftOlds = new LinkedHashSet<>();
            for (String oldName : oldNames) {
                if (!oldToNew.containsKey(oldName) && newNames.contains(oldName)) {
                    schemaDriftOlds.add(oldName);
                }
            }
            return new DriftPlan(hostName, true, Map.of(), Map.of(), Map.of(),
                    schemaDriftOlds, schemaDriftOlds, hints);
        }

        // 5) 反向映射（新 → 旧）与改写后的旧类字节
        Map<String, String> newToOld = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : oldToNew.entrySet()) {
            newToOld.put(entry.getValue(), entry.getKey());
        }
        Map<String, String> hostReferenceRemap = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : newToOld.entrySet()) {
            if (!entry.getKey().equals(entry.getValue())) {
                hostReferenceRemap.put(internalName(entry.getKey()), internalName(entry.getValue()));
            }
        }
        Map<String, byte[]> rewrittenBytes = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : oldToNew.entrySet()) {
            String oldName = entry.getKey();
            String newName = entry.getValue();
            if (oldName.equals(newName)) {
                continue;
            }
            byte[] newBytes = news.get(newName);
            if (newBytes == null) {
                hints.add(hostName + ": 匿名内部类 " + oldName + " 无法读取对应的新字节 " + newName
                        + "，已跳过该组，请重启应用");
                return new DriftPlan(hostName, true, Map.of(), Map.of(), Map.of(), Set.of(), Set.of(), hints);
            }
            try {
                rewrittenBytes.put(oldName, BytecodeNameRemapper.remap(newBytes, hostReferenceRemap));
            } catch (Throwable t) {
                HotReloadLog.debug("cannot rewrite anonymous class " + newName + " -> " + oldName + ": " + t);
                hints.add(hostName + ": 匿名内部类 " + oldName + " 字节码改名失败（" + t + "），已跳过该组，请重启应用");
                return new DriftPlan(hostName, true, Map.of(), Map.of(), Map.of(), Set.of(), Set.of(), hints);
            }
        }

        // 6) 无法迁移的旧类 / 新增匿名类：跳过并给 hint
        for (String oldName : unresolvedOlds) {
            hints.add(oldName + ": 旧匿名内部类已删除或无法匹配旧结构，已跳过重定义，如行为异常请重启应用");
        }
        Set<String> addedNewNames = new LinkedHashSet<>();
        for (String newName : newNames) {
            if (!imageNew.contains(newName)) {
                addedNewNames.add(newName);
                hints.add(newName + ": 新增匿名内部类无法在运行期加载，需重启应用后生效");
            }
        }

        return new DriftPlan(hostName, false, oldToNew, newToOld, rewrittenBytes, unresolvedOlds,
                addedNewNames, hints);
    }

    // ------------------------------------------------------------------
    // 结构快照 / 迁移计划模型
    // ------------------------------------------------------------------

    /**
     * 匿名类结构快照：父类、直接接口、声明字段/方法签名（均使用内部名，顺序无关）。
     */
    public static final class ClassStructure {

        private final String superName;
        private final List<String> interfaces;
        private final List<String> fields;
        private final List<String> methods;

        ClassStructure(String superName, List<String> interfaces, List<String> fields, List<String> methods) {
            this.superName = superName;
            this.interfaces = interfaces;
            this.fields = fields;
            this.methods = methods;
        }

        public String superName() {
            return superName;
        }

        public List<String> interfaces() {
            return interfaces;
        }

        public List<String> fields() {
            return fields;
        }

        public List<String> methods() {
            return methods;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof ClassStructure that)) {
                return false;
            }
            return Objects.equals(superName, that.superName)
                    && interfaces.equals(that.interfaces)
                    && fields.equals(that.fields)
                    && methods.equals(that.methods);
        }

        @Override
        public int hashCode() {
            return Objects.hash(superName, interfaces, fields, methods);
        }

        @Override
        public String toString() {
            return "ClassStructure{super=" + superName + ", interfaces=" + interfaces
                    + ", fields=" + fields + ", methods=" + methods + "}";
        }
    }

    /**
     * 某个宿主类匿名内部类的漂移迁移计划。
     */
    public static final class DriftPlan {

        private final String hostName;
        private final boolean groupSkipped;
        private final Map<String, String> oldToNew;
        private final Map<String, String> newToOld;
        private final Map<String, byte[]> rewrittenBytes;
        private final Set<String> unresolvedOldNames;
        private final Set<String> addedNewNames;
        private final List<String> hints;

        DriftPlan(String hostName, boolean groupSkipped, Map<String, String> oldToNew,
                  Map<String, String> newToOld, Map<String, byte[]> rewrittenBytes,
                  Set<String> unresolvedOldNames, Set<String> addedNewNames, List<String> hints) {
            this.hostName = hostName;
            this.groupSkipped = groupSkipped;
            this.oldToNew = Collections.unmodifiableMap(new LinkedHashMap<>(oldToNew));
            this.newToOld = Collections.unmodifiableMap(new LinkedHashMap<>(newToOld));
            this.rewrittenBytes = Collections.unmodifiableMap(new LinkedHashMap<>(rewrittenBytes));
            this.unresolvedOldNames = Collections.unmodifiableSet(new LinkedHashSet<>(unresolvedOldNames));
            this.addedNewNames = Collections.unmodifiableSet(new LinkedHashSet<>(addedNewNames));
            this.hints = List.copyOf(hints);
        }

        public String hostName() {
            return hostName;
        }

        /** 是否因口径不唯一/重名冲突而整组跳过。 */
        public boolean groupSkipped() {
            return groupSkipped;
        }

        /** 旧匿名类名 → 新匿名类名（内容来源，含同名恒等映射）；组跳过时为空。 */
        public Map<String, String> oldToNew() {
            return oldToNew;
        }

        /** 新匿名类名 → 旧匿名类名（宿主引用改写用，含同名恒等映射）；组跳过时为空。 */
        public Map<String, String> newToOld() {
            return newToOld;
        }

        /** 是否发生非恒等迁移（序号漂移）。 */
        public boolean hasDrift() {
            for (Map.Entry<String, String> entry : oldToNew.entrySet()) {
                if (!entry.getKey().equals(entry.getValue())) {
                    return true;
                }
            }
            return false;
        }

        /** 发生漂移、需要以新类字节改名后提交的旧匿名类名集合。 */
        public Set<String> driftedOldNames() {
            Set<String> names = new LinkedHashSet<>();
            for (Map.Entry<String, String> entry : oldToNew.entrySet()) {
                if (!entry.getKey().equals(entry.getValue())) {
                    names.add(entry.getKey());
                }
            }
            return names;
        }

        public boolean isDriftedOld(String oldName) {
            String newName = oldToNew.get(oldName);
            return newName != null && !newName.equals(oldName);
        }

        public boolean isUnresolvedOld(String oldName) {
            return unresolvedOldNames.contains(oldName);
        }

        public Set<String> unresolvedOldNames() {
            return unresolvedOldNames;
        }

        public Set<String> addedNewNames() {
            return addedNewNames;
        }

        /**
         * 该旧匿名类是否因「同名的新的匿名类结构不一致」而不可迁移（schema 漂移），
         * 而非被整体删除。schema 漂移时宿主新字节码仍引用该名字但构造器/字段表不兼容，
         * 必须连同宿主一起中止（fail-closed）；单纯删除（同名新类已被其它旧类认领）则只跳过该类。
         */
        public boolean isSchemaDriftOld(String oldName) {
            return unresolvedOldNames.contains(oldName) && addedNewNames.contains(oldName);
        }

        /**
         * 是否存在 schema 漂移（同名新匿名类结构不一致且无迁移目标）。存在时宿主同原子组必须
         * 中止重定义（fail-closed），不能仅跳过匿名类而放行宿主。
         */
        public boolean hasSchemaDrift() {
            for (String oldName : unresolvedOldNames) {
                if (addedNewNames.contains(oldName)) {
                    return true;
                }
            }
            return false;
        }

        /** 漂移旧匿名类改名后的字节（可直接提交重定义）；非漂移项返回 null。 */
        public byte[] rewrittenBytesFor(String oldName) {
            return rewrittenBytes.get(oldName);
        }

        public Map<String, byte[]> rewrittenBytes() {
            return rewrittenBytes;
        }

        /** 宿主类字节引用改写表：新匿名类内部名 → 旧匿名类内部名（仅非恒等项）。 */
        public Map<String, String> hostReferenceRemap() {
            Map<String, String> remap = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : newToOld.entrySet()) {
                if (!entry.getKey().equals(entry.getValue())) {
                    remap.put(internalName(entry.getKey()), internalName(entry.getValue()));
                }
            }
            return remap;
        }

        public List<String> hints() {
            return hints;
        }

        @Override
        public String toString() {
            return "DriftPlan{host=" + hostName + ", groupSkipped=" + groupSkipped
                    + ", oldToNew=" + oldToNew + ", unresolvedOld=" + unresolvedOldNames
                    + ", addedNew=" + addedNewNames + "}";
        }
    }
}
