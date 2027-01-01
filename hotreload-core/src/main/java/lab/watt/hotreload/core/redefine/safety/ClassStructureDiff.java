package lab.watt.hotreload.core.redefine.safety;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.RecordComponentVisitor;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 旧/新类结构差分（FR-SAFE-01）。
 *
 * <p>基于 ASM 解析新字节 + 旧类反射/旧字节快照做字段/方法/类级差分，输出结构化变更列表。
 * 字段/方法包含 name+descriptor+access；类级包含父类/接口、枚举常量顺序、Record 组件、
 * EnclosingMethod/InnerClasses、匿名/合成标记。</p>
 */
public final class ClassStructureDiff {

    private ClassStructureDiff() {
    }

    // ------------------------------------------------------------------
    // ClassInfo
    // ------------------------------------------------------------------

    /** 单个类的结构信息（内部名）。 */
    public static final class ClassInfo {
        private final String name;
        private final String superName;
        private final List<String> interfaces;
        private final List<FieldInfo> fields;
        private final List<MethodInfo> methods;
        private final boolean isEnum;
        private final boolean isInterface;
        private final List<String> enumConstants;
        private final List<String> recordComponents;
        private final String enclosingOwner;
        private final String enclosingName;
        private final String enclosingDesc;
        private final boolean synthetic;
        private final boolean anonymousLike;
        private final byte[] bytes;

        ClassInfo(String name, String superName, List<String> interfaces, List<FieldInfo> fields,
                  List<MethodInfo> methods, boolean isEnum, boolean isInterface, List<String> enumConstants,
                  List<String> recordComponents, String enclosingOwner, String enclosingName,
                  String enclosingDesc, boolean synthetic, boolean anonymousLike, byte[] bytes) {
            this.name = name;
            this.superName = superName;
            this.interfaces = interfaces;
            this.fields = fields;
            this.methods = methods;
            this.isEnum = isEnum;
            this.isInterface = isInterface;
            this.enumConstants = enumConstants;
            this.recordComponents = recordComponents;
            this.enclosingOwner = enclosingOwner;
            this.enclosingName = enclosingName;
            this.enclosingDesc = enclosingDesc;
            this.synthetic = synthetic;
            this.anonymousLike = anonymousLike;
            this.bytes = bytes;
        }

        public boolean isInterface() {
            return isInterface;
        }

        public String name() {
            return name;
        }

        public String superName() {
            return superName;
        }

        public List<String> interfaces() {
            return interfaces;
        }

        public List<FieldInfo> fields() {
            return fields;
        }

        public List<MethodInfo> methods() {
            return methods;
        }

        public boolean isEnum() {
            return isEnum;
        }

        public List<String> enumConstants() {
            return enumConstants;
        }

        public List<String> recordComponents() {
            return recordComponents;
        }

        public String enclosingOwner() {
            return enclosingOwner;
        }

        public String enclosingName() {
            return enclosingName;
        }

        public String enclosingDesc() {
            return enclosingDesc;
        }

        public boolean hasEnclosingMethod() {
            return enclosingOwner != null;
        }

        public boolean isSynthetic() {
            return synthetic;
        }

        public boolean isAnonymousLike() {
            return anonymousLike;
        }

        public byte[] bytes() {
            return bytes;
        }

        public boolean hasBytes() {
            return bytes != null && bytes.length > 0;
        }
    }

    /** 字段信息。 */
    public static final class FieldInfo {
        private final String name;
        private final String descriptor;
        private final int access;
        private final boolean isStatic;
        private final boolean isEnumConstant;

        FieldInfo(String name, String descriptor, int access, boolean isEnumConstant) {
            this.name = name;
            this.descriptor = descriptor;
            this.access = access;
            this.isStatic = (access & Opcodes.ACC_STATIC) != 0;
            this.isEnumConstant = isEnumConstant;
        }

        public String name() {
            return name;
        }

        public String descriptor() {
            return descriptor;
        }

        public int access() {
            return access;
        }

        public boolean isStatic() {
            return isStatic;
        }

        public boolean isEnumConstant() {
            return isEnumConstant;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof FieldInfo that)) {
                return false;
            }
            return access == that.access && isStatic == that.isStatic && isEnumConstant == that.isEnumConstant
                    && name.equals(that.name) && descriptor.equals(that.descriptor);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, descriptor, access);
        }

        @Override
        public String toString() {
            return name + ":" + descriptor + (isStatic ? ":static" : "");
        }
    }

    /** 方法信息。 */
    public static final class MethodInfo {
        private final String name;
        private final String descriptor;
        private final int access;
        private final boolean isStatic;

        MethodInfo(String name, String descriptor, int access) {
            this.name = name;
            this.descriptor = descriptor;
            this.access = access;
            this.isStatic = (access & Opcodes.ACC_STATIC) != 0;
        }

        public String name() {
            return name;
        }

        public String descriptor() {
            return descriptor;
        }

        public int access() {
            return access;
        }

        public boolean isStatic() {
            return isStatic;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof MethodInfo that)) {
                return false;
            }
            return access == that.access && isStatic == that.isStatic
                    && name.equals(that.name) && descriptor.equals(that.descriptor);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, descriptor, access);
        }

        @Override
        public String toString() {
            return name + descriptor + (isStatic ? ":static" : "");
        }
    }

    // ------------------------------------------------------------------
    // 构建 ClassInfo
    // ------------------------------------------------------------------

    public static ClassInfo fromBytes(byte[] classBytes) {
        if (classBytes == null || classBytes.length == 0) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(classBytes);
            final String[] name = new String[1];
            final String[] superName = new String[1];
            final List<String> interfaces = new ArrayList<>();
            final List<FieldInfo> fields = new ArrayList<>();
            final List<MethodInfo> methods = new ArrayList<>();
            final List<String> recordComponents = new ArrayList<>();
            final String[] enclosingOwner = new String[1];
            final String[] enclosingName = new String[1];
            final String[] enclosingDesc = new String[1];
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String className, String signature, String superNameValue,
                                  String[] interfaceNames) {
                    name[0] = className;
                    superName[0] = superNameValue;
                    if (interfaceNames != null) {
                        for (String itf : interfaceNames) {
                            interfaces.add(itf);
                        }
                    }
                }

                @Override
                public RecordComponentVisitor visitRecordComponent(String componentName, String componentDescriptor,
                                                                    String componentSignature) {
                    recordComponents.add(componentName + ":" + componentDescriptor);
                    return null;
                }

                @Override
                public FieldVisitor visitField(int access, String fieldName, String descriptor, String signature,
                                               Object value) {
                    boolean isEnumConstant = (access & Opcodes.ACC_ENUM) != 0;
                    fields.add(new FieldInfo(fieldName, descriptor, access, isEnumConstant));
                    return null;
                }

                @Override
                public MethodVisitor visitMethod(int access, String methodName, String descriptor, String signature,
                                                 String[] exceptions) {
                    if (!"<clinit>".equals(methodName)) {
                        methods.add(new MethodInfo(methodName, descriptor, access));
                    }
                    return null;
                }

                @Override
                public void visitOuterClass(String owner, String name, String descriptor) {
                    enclosingOwner[0] = owner;
                    enclosingName[0] = name;
                    enclosingDesc[0] = descriptor;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
            boolean isEnum = (reader.getAccess() & Opcodes.ACC_ENUM) != 0;
            boolean isInterface = (reader.getAccess() & Opcodes.ACC_INTERFACE) != 0;
            List<String> enumConstants = new ArrayList<>();
            for (FieldInfo field : fields) {
                if (field.isEnumConstant()) {
                    enumConstants.add(field.name());
                }
            }
            boolean synthetic = (reader.getAccess() & Opcodes.ACC_SYNTHETIC) != 0;
            boolean anonymousLike = isAnonymousLikeName(name[0]);
            return new ClassInfo(name[0], superName[0], interfaces, fields, methods, isEnum, isInterface,
                    enumConstants, recordComponents, enclosingOwner[0], enclosingName[0], enclosingDesc[0],
                    synthetic, anonymousLike, classBytes);
        } catch (Throwable t) {
            return null;
        }
    }

    public static ClassInfo fromClass(Class<?> cls) {
        if (cls == null) {
            return null;
        }
        try {
            String name = cls.getName().replace('.', '/');
            Class<?> superClass = cls.getSuperclass();
            String superName = superClass == null ? null : superClass.getName().replace('.', '/');
            List<String> interfaces = new ArrayList<>();
            for (Class<?> itf : cls.getInterfaces()) {
                interfaces.add(itf.getName().replace('.', '/'));
            }
            List<FieldInfo> fields = new ArrayList<>();
            for (Field field : cls.getDeclaredFields()) {
                int access = 0;
                if (Modifier.isPublic(field.getModifiers())) {
                    access |= Opcodes.ACC_PUBLIC;
                }
                if (Modifier.isPrivate(field.getModifiers())) {
                    access |= Opcodes.ACC_PRIVATE;
                }
                if (Modifier.isProtected(field.getModifiers())) {
                    access |= Opcodes.ACC_PROTECTED;
                }
                if (Modifier.isStatic(field.getModifiers())) {
                    access |= Opcodes.ACC_STATIC;
                }
                if (Modifier.isFinal(field.getModifiers())) {
                    access |= Opcodes.ACC_FINAL;
                }
                boolean isEnumConstant = cls.isEnum() && Modifier.isPublic(field.getModifiers())
                        && Modifier.isStatic(field.getModifiers()) && Modifier.isFinal(field.getModifiers())
                        && field.getType() == cls;
                fields.add(new FieldInfo(field.getName(),
                        org.objectweb.asm.Type.getType(field.getType()).getDescriptor(), access, isEnumConstant));
            }
            List<MethodInfo> methods = new ArrayList<>();
            for (Method method : cls.getDeclaredMethods()) {
                int access = 0;
                if (Modifier.isPublic(method.getModifiers())) {
                    access |= Opcodes.ACC_PUBLIC;
                }
                if (Modifier.isPrivate(method.getModifiers())) {
                    access |= Opcodes.ACC_PRIVATE;
                }
                if (Modifier.isProtected(method.getModifiers())) {
                    access |= Opcodes.ACC_PROTECTED;
                }
                if (Modifier.isStatic(method.getModifiers())) {
                    access |= Opcodes.ACC_STATIC;
                }
                if (Modifier.isAbstract(method.getModifiers())) {
                    access |= Opcodes.ACC_ABSTRACT;
                }
                methods.add(new MethodInfo(method.getName(),
                        org.objectweb.asm.Type.getMethodDescriptor(method), access));
            }
            for (Constructor<?> constructor : cls.getDeclaredConstructors()) {
                int access = 0;
                if (Modifier.isPublic(constructor.getModifiers())) {
                    access |= Opcodes.ACC_PUBLIC;
                }
                methods.add(new MethodInfo("<init>",
                        org.objectweb.asm.Type.getConstructorDescriptor(constructor), access));
            }
            boolean isEnum = cls.isEnum();
            boolean isInterface = cls.isInterface();
            List<String> enumConstants = new ArrayList<>();
            for (FieldInfo field : fields) {
                if (field.isEnumConstant()) {
                    enumConstants.add(field.name());
                }
            }
            boolean synthetic = cls.isSynthetic();
            boolean anonymousLike = cls.isAnonymousClass() || isAnonymousLikeName(name);
            // 反射构建也要补齐 EnclosingMethod 信息：匿名/局部类旧信息缺 enclosing 会导致
            // hasEnclosingMethod()=false 与新字节 true 不一致，被 LocalClassGuard 误判为漂移（fail-closed 误拒）。
            String encOwner = null;
            String encName = null;
            String encDesc = null;
            try {
                java.lang.reflect.Method encMethod = cls.getEnclosingMethod();
                if (encMethod != null) {
                    encOwner = encMethod.getDeclaringClass().getName().replace('.', '/');
                    encName = encMethod.getName();
                    encDesc = org.objectweb.asm.Type.getMethodDescriptor(encMethod);
                } else {
                    java.lang.reflect.Constructor<?> encCtor = cls.getEnclosingConstructor();
                    if (encCtor != null) {
                        encOwner = encCtor.getDeclaringClass().getName().replace('.', '/');
                        encName = "<init>";
                        encDesc = org.objectweb.asm.Type.getConstructorDescriptor(encCtor);
                    }
                }
            } catch (Throwable ignored) {
                // 取不到封闭方法时保持 null，与旧行为一致
            }
            return new ClassInfo(name, superName, interfaces, fields, methods, isEnum, isInterface,
                    enumConstants, List.of(), encOwner, encName, encDesc, synthetic, anonymousLike, null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isAnonymousLikeName(String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return false;
        }
        String simple = internalName.substring(internalName.lastIndexOf('/') + 1);
        int dollar = simple.lastIndexOf('$');
        if (dollar <= 0 || dollar == simple.length() - 1) {
            return false;
        }
        for (int i = dollar + 1; i < simple.length(); i++) {
            if (!Character.isDigit(simple.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // DiffResult
    // ------------------------------------------------------------------

    /** 两个 ClassInfo 之间的结构化差异。 */
    public static final class DiffResult {
        private final ClassInfo oldInfo;
        private final ClassInfo newInfo;
        private final List<FieldInfo> addedFields = new ArrayList<>();
        private final List<FieldInfo> removedFields = new ArrayList<>();
        private final List<FieldInfo> changedFields = new ArrayList<>();
        private final List<MethodInfo> addedMethods = new ArrayList<>();
        private final List<MethodInfo> removedMethods = new ArrayList<>();
        private final List<MethodInfo> changedMethods = new ArrayList<>();
        private boolean superclassChanged;
        private final List<String> interfacesAdded = new ArrayList<>();
        private final List<String> interfacesRemoved = new ArrayList<>();
        private boolean enumConstantsRemoved;
        private boolean enumConstantsReordered;
        private boolean recordComponentsChanged;
        private boolean enclosingChanged;
        private final boolean anonymousLike;
        private final boolean synthetic;

        DiffResult(ClassInfo oldInfo, ClassInfo newInfo) {
            this.oldInfo = oldInfo;
            this.newInfo = newInfo;
            this.anonymousLike = oldInfo != null && oldInfo.isAnonymousLike() || newInfo != null && newInfo.isAnonymousLike();
            this.synthetic = oldInfo != null && oldInfo.isSynthetic() || newInfo != null && newInfo.isSynthetic();
            if (oldInfo != null && newInfo != null) {
                diffFields(oldInfo, newInfo);
                diffMethods(oldInfo, newInfo);
                diffClassLevel(oldInfo, newInfo);
            }
        }

        private void diffFields(ClassInfo oldInfo, ClassInfo newInfo) {
            Map<String, FieldInfo> oldByName = new LinkedHashMap<>();
            for (FieldInfo field : oldInfo.fields()) {
                oldByName.put(field.name(), field);
            }
            Map<String, FieldInfo> newByName = new LinkedHashMap<>();
            for (FieldInfo field : newInfo.fields()) {
                newByName.put(field.name(), field);
            }
            for (FieldInfo field : newInfo.fields()) {
                FieldInfo old = oldByName.get(field.name());
                if (old == null) {
                    addedFields.add(field);
                } else if (!old.descriptor().equals(field.descriptor()) || old.isStatic() != field.isStatic()
                        || (old.isEnumConstant() != field.isEnumConstant())) {
                    changedFields.add(field);
                }
            }
            for (FieldInfo field : oldInfo.fields()) {
                if (!newByName.containsKey(field.name())) {
                    removedFields.add(field);
                }
            }
        }

        private void diffMethods(ClassInfo oldInfo, ClassInfo newInfo) {
            Map<String, MethodInfo> oldByNameDesc = new LinkedHashMap<>();
            for (MethodInfo method : oldInfo.methods()) {
                oldByNameDesc.put(methodKey(method), method);
            }
            Map<String, MethodInfo> newByNameDesc = new LinkedHashMap<>();
            for (MethodInfo method : newInfo.methods()) {
                newByNameDesc.put(methodKey(method), method);
            }
            for (MethodInfo method : newInfo.methods()) {
                if (!oldByNameDesc.containsKey(methodKey(method))) {
                    addedMethods.add(method);
                }
            }
            for (MethodInfo method : oldInfo.methods()) {
                MethodInfo next = newByNameDesc.get(methodKey(method));
                if (next == null) {
                    removedMethods.add(method);
                } else if (next.isStatic() != method.isStatic()) {
                    changedMethods.add(next);
                }
            }
        }

        private void diffClassLevel(ClassInfo oldInfo, ClassInfo newInfo) {
            superclassChanged = !Objects.equals(oldInfo.superName(), newInfo.superName());
            Set<String> oldIfaces = new LinkedHashSet<>(oldInfo.interfaces());
            Set<String> newIfaces = new LinkedHashSet<>(newInfo.interfaces());
            for (String itf : newIfaces) {
                if (!oldIfaces.contains(itf)) {
                    interfacesAdded.add(itf);
                }
            }
            for (String itf : oldIfaces) {
                if (!newIfaces.contains(itf)) {
                    interfacesRemoved.add(itf);
                }
            }
            // 枚举常量：删除已有常量 / 顺序变化（尾部追加除外）
            List<String> oldConstants = oldInfo.enumConstants();
            List<String> newConstants = newInfo.enumConstants();
            if (!oldConstants.equals(newConstants)) {
                boolean tailAppend = isTailAppend(oldConstants, newConstants);
                if (!tailAppend) {
                    enumConstantsRemoved = true;
                    enumConstantsReordered = !oldConstants.equals(newConstants);
                } else {
                    enumConstantsRemoved = false;
                    enumConstantsReordered = false;
                }
            } else {
                enumConstantsRemoved = false;
                enumConstantsReordered = false;
            }
            recordComponentsChanged = !oldInfo.recordComponents().equals(newInfo.recordComponents());
            enclosingChanged = !Objects.equals(oldInfo.enclosingOwner(), newInfo.enclosingOwner())
                    || !Objects.equals(oldInfo.enclosingName(), newInfo.enclosingName());
        }

        private static boolean isTailAppend(List<String> oldConstants, List<String> newConstants) {
            if (newConstants.size() <= oldConstants.size()) {
                return false;
            }
            for (int i = 0; i < oldConstants.size(); i++) {
                if (!oldConstants.get(i).equals(newConstants.get(i))) {
                    return false;
                }
            }
            return true;
        }

        private static String methodKey(MethodInfo method) {
            return method.name() + method.descriptor();
        }

        public ClassInfo oldInfo() {
            return oldInfo;
        }

        public ClassInfo newInfo() {
            return newInfo;
        }

        public List<FieldInfo> addedFields() {
            return addedFields;
        }

        public List<FieldInfo> removedFields() {
            return removedFields;
        }

        public List<FieldInfo> changedFields() {
            return changedFields;
        }

        public List<MethodInfo> addedMethods() {
            return addedMethods;
        }

        public List<MethodInfo> removedMethods() {
            return removedMethods;
        }

        public List<MethodInfo> changedMethods() {
            return changedMethods;
        }

        public boolean superclassChanged() {
            return superclassChanged;
        }

        public List<String> interfacesAdded() {
            return interfacesAdded;
        }

        public List<String> interfacesRemoved() {
            return interfacesRemoved;
        }

        public boolean enumConstantsRemoved() {
            return enumConstantsRemoved;
        }

        public boolean enumConstantsReordered() {
            return enumConstantsReordered;
        }

        public boolean recordComponentsChanged() {
            return recordComponentsChanged;
        }

        public boolean enclosingChanged() {
            return enclosingChanged;
        }

        public boolean anonymousLike() {
            return anonymousLike;
        }

        public boolean synthetic() {
            return synthetic;
        }

        public boolean hasAddedInstanceFields() {
            return addedFields.stream().anyMatch(f -> !f.isStatic());
               }

        public boolean hasAddedStaticFields() {
            return addedFields.stream().anyMatch(FieldInfo::isStatic);
        }

        public boolean hasDeletedFields() {
            return !removedFields.isEmpty();
        }

        public boolean hasDeletedMethods() {
            return !removedMethods.isEmpty();
        }

        public boolean hasChangedMethods() {
            return !changedMethods.isEmpty();
        }

        public boolean hasDeletedOrChangedMembers() {
            return hasDeletedFields() || hasDeletedMethods() || hasChangedMethods() || !changedFields.isEmpty();
        }

        /** 需要进入删除成员分析的成员（删除字段/方法 + 描述符/签名变化）。 */
        public List<MemberRef> removedOrChangedMembers() {
            List<MemberRef> result = new ArrayList<>();
            for (FieldInfo field : removedFields) {
                result.add(new MemberRef(field.name(), field.descriptor(), true));
            }
            for (FieldInfo field : changedFields) {
                result.add(new MemberRef(field.name(), field.descriptor(), true));
            }
            for (MethodInfo method : removedMethods) {
                result.add(new MemberRef(method.name(), method.descriptor(), false));
            }
            for (MethodInfo method : changedMethods) {
                result.add(new MemberRef(method.name(), method.descriptor(), false));
            }
            return result;
        }
    }

    /** 成员引用（name+descriptor+是否字段）。 */
    public static final class MemberRef {
        private final String name;
        private final String descriptor;
        private final boolean field;

        MemberRef(String name, String descriptor, boolean field) {
            this.name = name;
            this.descriptor = descriptor;
            this.field = field;
        }

        public String name() {
            return name;
        }

        public String descriptor() {
            return descriptor;
        }

        public boolean isField() {
            return field;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof MemberRef that)) {
                return false;
            }
            return field == that.field && name.equals(that.name) && descriptor.equals(that.descriptor);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, descriptor, field);
        }

        @Override
        public String toString() {
            return (field ? "field " : "method ") + name + descriptor;
        }
    }

    public static DiffResult diff(ClassInfo oldInfo, ClassInfo newInfo) {
        return new DiffResult(oldInfo, newInfo);
    }
}
