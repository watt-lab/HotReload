package lab.watt.hotreload.core.redefine.safety;

import lab.watt.hotreload.core.HotReloadLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 删除成员读者扫描器（FR-SAFE-02/03）。
 *
 * <p>构建 pre/post 类型世界，逐类 ASM 采集 FieldInsn/MethodInsn/InvokeDynamic 引导 Handle/
 * LDC Handle/ConstantDynamic 引导参数，并按 JVMS 5.4.3.2/5.4.3.3/5.4.6 解析字段/方法引用，
 * 输出五类结果 + inconclusive。读取不到字节归入 inconclusive（按 owner 归属）；读者字节码
 * 本身解析失败则全局 fail-closed。</p>
 */
final class RemovedMemberScanner {

    private RemovedMemberScanner() {
    }

    /** 一条字节码引用（字段或方法）。 */
    static final class Reference {
        final String readerClass;
        final String refKind;
        final String owner;
        final String name;
        final String desc;
        final boolean field;
        final boolean virtual;
        final boolean interfaceCall;

        Reference(String readerClass, String refKind, String owner, String name, String desc,
                   boolean field, boolean virtual, boolean interfaceCall) {
            this.readerClass = readerClass;
            this.refKind = refKind;
            this.owner = owner;
            this.name = name;
            this.desc = desc;
            this.field = field;
            this.virtual = virtual;
            this.interfaceCall = interfaceCall;
        }
    }

    /** 字段/方法解析结果：声明类 ClassInfo 或 null。 */
    static final class Resolution {
        final ClassStructureDiff.ClassInfo declaring;

        Resolution(ClassStructureDiff.ClassInfo declaring) {
            this.declaring = declaring;
        }

        boolean present() {
            return declaring != null;
        }
    }

    // ------------------------------------------------------------------
    // 类型世界构建
    // ------------------------------------------------------------------

    /**
     * 构建类型世界：从已加载类旧定义构建（反射拿结构 + 读旧字节做指令级扫描），再用 overrides 覆盖。
     *
     * @param allLoaded    全部已加载类
     * @param overrides   新字节覆盖表（内部名 → 字节），用于构建 post 世界
     * @param readBytesFn 读取已加载类字节的回调（内部名 → 字节或 null）
     */
    static Map<String, ClassStructureDiff.ClassInfo> buildWorld(Class<?>[] allLoaded,
                                                                 Map<String, byte[]> overrides,
                                                                 Function<String, byte[]> readBytesFn) {
        Map<String, ClassStructureDiff.ClassInfo> world = new HashMap<>();
        if (allLoaded != null) {
            for (Class<?> cls : allLoaded) {
                if (cls == null || isPlatformClass(cls)) {
                    continue;
                }
                String internal = cls.getName().replace('.', '/');
                if (world.containsKey(internal)) {
                    continue;
                }
                byte[] bytes = readBytesFn == null ? null : readBytesFn.apply(internal);
                ClassStructureDiff.ClassInfo info = bytes == null
                        ? ClassStructureDiff.fromClass(cls)
                        : ClassStructureDiff.fromBytes(bytes);
                if (info == null) {
                    info = ClassStructureDiff.fromClass(cls);
                }
                if (info != null) {
                    world.put(internal, info);
                }
            }
        }
        if (overrides != null) {
            for (Map.Entry<String, byte[]> entry : overrides.entrySet()) {
                ClassStructureDiff.ClassInfo info = ClassStructureDiff.fromBytes(entry.getValue());
                if (info != null) {
                    world.put(entry.getKey(), info);
                }
            }
        }
        return world;
    }

    static boolean isPlatformClass(Class<?> cls) {
        if (cls == null || cls.isPrimitive() || cls.isArray()) {
            return true;
        }
        String name = cls.getName();
        return name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.")
                || name.startsWith("sun.") || name.startsWith("com.sun.");
    }

    // ------------------------------------------------------------------
    // 引用采集
    // ------------------------------------------------------------------

    /**
     * 扫描一个类的字节码，采集全部字段/方法引用；解析失败返回 null（由调用方全局 fail-closed）。
     */
    static List<Reference> scanReferences(byte[] bytes, String readerInternalName) {
        List<Reference> refs = new ArrayList<>();
        try {
            ClassReader reader = new ClassReader(bytes);
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                                 String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDesc) {
                            refs.add(new Reference(readerInternalName, opcodeName(opcode), owner, fieldName,
                                    fieldDesc, true, false, false));
                        }

                        @Override
                        public void visitMethodInsn(int opcode, String owner, String methodName, String methodDesc,
                                                    boolean isInterface) {
                            boolean virtual = opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE;
                            refs.add(new Reference(readerInternalName, opcodeName(opcode), owner, methodName,
                                    methodDesc, false, virtual, isInterface));
                        }

                        @Override
                        public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethod,
                                                           Object... bootstrapArgs) {
                            addConstant(bootstrapMethod, bootstrapArgs);
                        }

                        @Override
                        public void visitLdcInsn(Object value) {
                            if (value instanceof Handle handle) {
                                addHandle(handle);
                            } else if (value instanceof ConstantDynamic dynamic) {
                                addHandle(dynamic.getBootstrapMethod());
                                Object[] args = new Object[dynamic.getBootstrapMethodArgumentCount()];
                                for (int i = 0; i < args.length; i++) {
                                    args[i] = dynamic.getBootstrapMethodArgument(i);
                                }
                                addConstant(dynamic.getBootstrapMethod(), args);
                            }
                        }

                        private void addConstant(Handle primary, Object... more) {
                            addHandle(primary);
                            if (more != null) {
                                for (Object arg : more) {
                                    if (arg instanceof Handle handle) {
                                        addHandle(handle);
                                    } else if (arg instanceof ConstantDynamic dynamic) {
                                        addHandle(dynamic.getBootstrapMethod());
                                        Object[] args = new Object[dynamic.getBootstrapMethodArgumentCount()];
                                        for (int i = 0; i < args.length; i++) {
                                            args[i] = dynamic.getBootstrapMethodArgument(i);
                                        }
                                        addConstant(null, args);
                                    }
                                }
                            }
                        }

                        private void addHandle(Handle handle) {
                            if (handle == null) {
                                return;
                            }
                            boolean isField = handle.getTag() == Opcodes.H_GETFIELD
                                    || handle.getTag() == Opcodes.H_GETSTATIC
                                    || handle.getTag() == Opcodes.H_PUTFIELD
                                    || handle.getTag() == Opcodes.H_PUTSTATIC;
                            boolean virtual = handle.getTag() == Opcodes.H_INVOKEVIRTUAL
                                    || handle.getTag() == Opcodes.H_INVOKEINTERFACE;
                            refs.add(new Reference(readerInternalName, "HANDLE:" + handleTagSuffix(handle.getTag()),
                                    handle.getOwner(), handle.getName(), handle.getDesc(),
                                    isField, virtual, false));
                        }
                    };
                }
            }, ClassReader.SKIP_FRAMES);
        } catch (Throwable t) {
            HotReloadLog.debug("cannot parse reader class " + readerInternalName + ": " + t);
            return null;
        }
        return refs;
    }

    private static String opcodeName(int opcode) {
        return switch (opcode) {
            case Opcodes.GETSTATIC -> "GETSTATIC";
            case Opcodes.PUTSTATIC -> "PUTSTATIC";
            case Opcodes.GETFIELD -> "GETFIELD";
            case Opcodes.PUTFIELD -> "PUTFIELD";
            case Opcodes.INVOKEVIRTUAL -> "INVOKEVIRTUAL";
            case Opcodes.INVOKESPECIAL -> "INVOKESPECIAL";
            case Opcodes.INVOKESTATIC -> "INVOKESTATIC";
            case Opcodes.INVOKEINTERFACE -> "INVOKEINTERFACE";
            default -> "OP_" + opcode;
        };
    }

    private static String handleTagSuffix(int tag) {
        return switch (tag) {
            case Opcodes.H_GETFIELD -> "GETFIELD";
            case Opcodes.H_GETSTATIC -> "GETSTATIC";
            case Opcodes.H_PUTFIELD -> "PUTFIELD";
            case Opcodes.H_PUTSTATIC -> "PUTSTATIC";
            case Opcodes.H_INVOKEVIRTUAL -> "INVOKEVIRTUAL";
            case Opcodes.H_INVOKESPECIAL -> "INVOKESPECIAL";
            case Opcodes.H_INVOKESTATIC -> "INVOKESTATIC";
            case Opcodes.H_INVOKEINTERFACE -> "INVOKEINTERFACE";
            case Opcodes.H_NEWINVOKESPECIAL -> "NEWINVOKESPECIAL";
            default -> "H" + tag;
        };
    }

    // ------------------------------------------------------------------
    // 字段/方法解析（JVMS 5.4.3.2 / 5.4.3.3 / 5.4.6）
    // ------------------------------------------------------------------

    /**
     * 字段解析：自身 → 父接口 → 父类（FR-SAFE-02）。
     */
    static Resolution resolveField(Map<String, ClassStructureDiff.ClassInfo> world, String owner,
                                   String name, String desc) {
        Set<String> visited = new LinkedHashSet<>();
        List<String> queue = new ArrayList<>();
        queue.add(owner);
        while (!queue.isEmpty()) {
            String current = queue.remove(0);
            if (current == null || !visited.add(current)) {
                continue;
            }
            ClassStructureDiff.ClassInfo info = world.get(current);
            if (info == null) {
                continue;
            }
            for (ClassStructureDiff.FieldInfo field : info.fields()) {
                if (field.name().equals(name) && field.descriptor().equals(desc)) {
                    return new Resolution(info);
                }
            }
            if (isInterface(info)) {
                for (String itf : info.interfaces()) {
                    if (visited.add(itf)) {
                        queue.add(0, itf);
                    }
                }
            }
            if (info.superName() != null) {
                queue.add(0, info.superName());
            }
        }
        return new Resolution(null);
    }

    /**
     * 方法解析：静态/special/private 自身→父类；虚方法自身→父类→父接口。
     */
    static Resolution resolveMethod(Map<String, ClassStructureDiff.ClassInfo> world, String owner,
                                    String name, String desc, boolean virtual, boolean interfaceCall) {
        Set<String> visited = new LinkedHashSet<>();
        List<String> queue = new ArrayList<>();
        queue.add(owner);
        while (!queue.isEmpty()) {
            String current = queue.remove(0);
            if (current == null || !visited.add(current)) {
                continue;
            }
            ClassStructureDiff.ClassInfo info = world.get(current);
            if (info == null) {
                continue;
            }
            for (ClassStructureDiff.MethodInfo method : info.methods()) {
                if (method.name().equals(name) && method.descriptor().equals(desc)) {
                    return new Resolution(info);
                }
            }
            if (virtual) {
                if (info.superName() != null) {
                    queue.add(0, info.superName());
                }
                for (String itf : info.interfaces()) {
                    if (visited.add(itf)) {
                        queue.add(0, itf);
                    }
                }
            } else {
                if (info.superName() != null && !isInterface(info)) {
                    queue.add(0, info.superName());
                }
                for (String itf : info.interfaces()) {
                    if (visited.add(itf)) {
                        queue.add(0, itf);
                    }
                }
            }
        }
        return new Resolution(null);
    }

    private static boolean isInterface(ClassStructureDiff.ClassInfo info) {
        return info != null && info.isInterface();
    }

    static boolean isPlatformInternalName(String internalName) {
        if (internalName == null) {
            return true;
        }
        return internalName.startsWith("java/") || internalName.startsWith("javax/")
                || internalName.startsWith("jdk/") || internalName.startsWith("sun/")
                || internalName.startsWith("com/sun/");
    }
}
