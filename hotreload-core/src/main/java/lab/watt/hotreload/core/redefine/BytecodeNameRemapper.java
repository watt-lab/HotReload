package lab.watt.hotreload.core.redefine;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.RecordComponentVisitor;
import org.objectweb.asm.Type;
import org.objectweb.asm.TypePath;

import java.util.HashMap;
import java.util.Map;

/**
 * 基于 ASM core 的字节码类名引用改写器，等价于 asm-commons 的 {@code ClassRemapper + SimpleRemapper}。
 *
 * <p>hotreload-core 只声明了 asm core 依赖（无 asm-commons），因此这里用
 * {@link ClassVisitor}/{@link MethodVisitor} 实现同样的能力：按「内部类名 → 内部类名」映射表改写
 * 类自身名称、父类/接口、描述符/泛型签名、字段与方法引用的 owner、类型指令、ldc/invokedynamic
 * 常量（Type/Handle/ConstantDynamic）、try-catch 类型、栈帧类型、局部变量与注解中的类型引用；
 * 映射表未命中的名字保持原样。</p>
 */
final class BytecodeNameRemapper {

    private BytecodeNameRemapper() {
    }

    /**
     * 改写类文件中的内部类名引用；映射为空时原样返回。
     */
    static byte[] remap(byte[] classBytes, Map<String, String> internalNameMap) {
        if (classBytes == null || internalNameMap == null || internalNameMap.isEmpty()) {
            return classBytes;
        }
        Map<String, String> map = new HashMap<>(internalNameMap);
        ClassReader reader = new ClassReader(classBytes);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new RemapClassVisitor(writer, map), 0);
        return writer.toByteArray();
    }

    // ------------------------------------------------------------------
    // 名字 / 描述符 / 签名映射
    // ------------------------------------------------------------------

    private static String mapInternal(String internalName, Map<String, String> map) {
        if (internalName == null) {
            return null;
        }
        String mapped = map.get(internalName);
        return mapped != null ? mapped : internalName;
    }

    /**
     * 映射内部类名或数组描述符（用于 visitTypeInsn / visitTryCatchBlock / 帧类型等位置）。
     */
    private static String mapType(String type, Map<String, String> map) {
        if (type == null || type.isEmpty()) {
            return type;
        }
        if (type.charAt(0) == '[') {
            return mapDescriptor(type, map);
        }
        return mapInternal(type, map);
    }

    /**
     * 映射字段/方法描述符中的所有 {@code Lxxx;} 类型。
     */
    private static String mapDescriptor(String descriptor, Map<String, String> map) {
        if (descriptor == null) {
            return null;
        }
        StringBuilder out = null;
        int i = 0;
        int length = descriptor.length();
        while (i < length) {
            char ch = descriptor.charAt(i);
            if (ch == 'L') {
                int end = descriptor.indexOf(';', i + 1);
                if (end < 0) {
                    if (out != null) {
                        out.append(descriptor, i, length);
                    }
                    return out == null ? descriptor : out.toString();
                }
                String name = descriptor.substring(i + 1, end);
                String mapped = map.get(name);
                if (mapped != null) {
                    if (out == null) {
                        out = new StringBuilder(descriptor.length() + 16).append(descriptor, 0, i + 1);
                    } else {
                        out.append(descriptor, i, i + 1);
                    }
                    out.append(mapped).append(';');
                    i = end + 1;
                    continue;
                }
                if (out != null) {
                    out.append(descriptor, i, end + 1);
                }
                i = end + 1;
                continue;
            }
            if (out != null) {
                out.append(ch);
            }
            i++;
        }
        return out == null ? descriptor : out.toString();
    }

    /**
     * 映射泛型签名中的 {@code Lxxx;} 类名（保留 {@code <...>} 泛型参数与 {@code .Inner} 后缀结构）。
     */
    private static String mapSignature(String signature, Map<String, String> map) {
        if (signature == null) {
            return null;
        }
        StringBuilder out = null;
        int i = 0;
        int length = signature.length();
        while (i < length) {
            char ch = signature.charAt(i);
            if (ch == 'L') {
                int start = i + 1;
                int end = start;
                while (end < length) {
                    char current = signature.charAt(end);
                    if (current == ';' || current == '<' || current == '.') {
                        break;
                    }
                    end++;
                }
                String name = signature.substring(start, end);
                String mapped = map.get(name);
                if (mapped != null) {
                    if (out == null) {
                        out = new StringBuilder(signature.length() + 16).append(signature, 0, start);
                    } else {
                        out.append(signature, i, start);
                    }
                    out.append(mapped);
                    i = end;
                    continue;
                }
                if (out != null) {
                    out.append(signature, i, end);
                }
                i = end;
                continue;
            }
            if (out != null) {
                out.append(ch);
            }
            i++;
        }
        return out == null ? signature : out.toString();
    }

    private static String[] mapTypes(String[] names, Map<String, String> map) {
        if (names == null) {
            return null;
        }
        String[] mapped = new String[names.length];
        for (int i = 0; i < names.length; i++) {
            mapped[i] = mapInternal(names[i], map);
        }
        return mapped;
    }

    // ------------------------------------------------------------------
    // 常量（ldc / invokedynamic / 注解值）
    // ------------------------------------------------------------------

    private static Object mapConstant(Object value, Map<String, String> map) {
        if (value instanceof Type type) {
            return Type.getType(mapDescriptor(type.getDescriptor(), map));
        }
        if (value instanceof Handle handle) {
            return mapHandle(handle, map);
        }
        if (value instanceof ConstantDynamic constantDynamic) {
            int argumentCount = constantDynamic.getBootstrapMethodArgumentCount();
            Object[] arguments = new Object[argumentCount];
            for (int i = 0; i < argumentCount; i++) {
                arguments[i] = mapConstant(constantDynamic.getBootstrapMethodArgument(i), map);
            }
            return new ConstantDynamic(constantDynamic.getName(),
                    mapDescriptor(constantDynamic.getDescriptor(), map),
                    mapHandle(constantDynamic.getBootstrapMethod(), map), arguments);
        }
        return value;
    }

    private static Object[] mapConstants(Object[] values, Map<String, String> map) {
        if (values == null) {
            return null;
        }
        Object[] mapped = new Object[values.length];
        for (int i = 0; i < values.length; i++) {
            mapped[i] = mapConstant(values[i], map);
        }
        return mapped;
    }

    private static Handle mapHandle(Handle handle, Map<String, String> map) {
        if (handle == null) {
            return null;
        }
        return new Handle(handle.getTag(), mapInternal(handle.getOwner(), map), handle.getName(),
                mapDescriptor(handle.getDesc(), map), handle.isInterface());
    }

    private static Object[] mapFrameTypes(Object[] types, Map<String, String> map) {
        if (types == null || types.length == 0) {
            return types;
        }
        Object[] mapped = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            Object type = types[i];
            mapped[i] = type instanceof String name ? mapType(name, map) : type;
        }
        return mapped;
    }

    // ------------------------------------------------------------------
    // ClassVisitor
    // ------------------------------------------------------------------

    private static final class RemapClassVisitor extends ClassVisitor {

        private final Map<String, String> map;

        RemapClassVisitor(ClassVisitor delegate, Map<String, String> map) {
            super(Opcodes.ASM9, delegate);
            this.map = map;
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName,
                          String[] interfaces) {
            super.visit(version, access, mapType(name, map), mapSignature(signature, map),
                    mapInternal(superName, map), mapTypes(interfaces, map));
        }

        @Override
        public void visitOuterClass(String owner, String name, String descriptor) {
            super.visitOuterClass(mapInternal(owner, map), name, mapDescriptor(descriptor, map));
        }

        @Override
        public void visitInnerClass(String name, String outerName, String innerName, int access) {
            super.visitInnerClass(mapInternal(name, map), mapInternal(outerName, map), innerName, access);
        }

        @Override
        public void visitNestHost(String nestHost) {
            super.visitNestHost(mapInternal(nestHost, map));
        }

        @Override
        public void visitNestMember(String nestMember) {
            super.visitNestMember(mapInternal(nestMember, map));
        }

        @Override
        public void visitPermittedSubclass(String permittedSubclass) {
            super.visitPermittedSubclass(mapInternal(permittedSubclass, map));
        }

        @Override
        public RecordComponentVisitor visitRecordComponent(String name, String descriptor, String signature) {
            return super.visitRecordComponent(name, mapDescriptor(descriptor, map), mapSignature(signature, map));
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            return wrapAnnotation(super.visitAnnotation(mapDescriptor(descriptor, map), visible), map);
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String descriptor,
                                                     boolean visible) {
            return wrapAnnotation(
                    super.visitTypeAnnotation(typeRef, typePath, mapDescriptor(descriptor, map), visible), map);
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            FieldVisitor fieldVisitor = super.visitField(access, name, mapDescriptor(descriptor, map),
                    mapSignature(signature, map), value);
            return fieldVisitor == null ? null : new RemapFieldVisitor(fieldVisitor, map);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                         String[] exceptions) {
            MethodVisitor methodVisitor = super.visitMethod(access, name, mapDescriptor(descriptor, map),
                    mapSignature(signature, map), mapTypes(exceptions, map));
            return methodVisitor == null ? null : new RemapMethodVisitor(methodVisitor, map);
        }
    }

    private static final class RemapFieldVisitor extends FieldVisitor {

        private final Map<String, String> map;

        RemapFieldVisitor(FieldVisitor delegate, Map<String, String> map) {
            super(Opcodes.ASM9, delegate);
            this.map = map;
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            return wrapAnnotation(super.visitAnnotation(mapDescriptor(descriptor, map), visible), map);
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String descriptor,
                                                     boolean visible) {
            return wrapAnnotation(
                    super.visitTypeAnnotation(typeRef, typePath, mapDescriptor(descriptor, map), visible), map);
        }
    }

    private static final class RemapMethodVisitor extends MethodVisitor {

        private final Map<String, String> map;

        RemapMethodVisitor(MethodVisitor delegate, Map<String, String> map) {
            super(Opcodes.ASM9, delegate);
            this.map = map;
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            return wrapAnnotation(super.visitAnnotation(mapDescriptor(descriptor, map), visible), map);
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String descriptor,
                                                     boolean visible) {
            return wrapAnnotation(
                    super.visitTypeAnnotation(typeRef, typePath, mapDescriptor(descriptor, map), visible), map);
        }

        @Override
        public AnnotationVisitor visitParameterAnnotation(int parameter, String descriptor, boolean visible) {
            return wrapAnnotation(super.visitParameterAnnotation(parameter, mapDescriptor(descriptor, map), visible),
                    map);
        }

        @Override
        public AnnotationVisitor visitInsnAnnotation(int typeRef, TypePath typePath, String descriptor,
                                                     boolean visible) {
            return wrapAnnotation(
                    super.visitInsnAnnotation(typeRef, typePath, mapDescriptor(descriptor, map), visible), map);
        }

        @Override
        public AnnotationVisitor visitTryCatchAnnotation(int typeRef, TypePath typePath, String descriptor,
                                                         boolean visible) {
            return wrapAnnotation(
                    super.visitTryCatchAnnotation(typeRef, typePath, mapDescriptor(descriptor, map), visible), map);
        }

        @Override
        public AnnotationVisitor visitLocalVariableAnnotation(int typeRef, TypePath typePath, Label[] start,
                                                              Label[] end, int[] index, String descriptor,
                                                              boolean visible) {
            return wrapAnnotation(super.visitLocalVariableAnnotation(typeRef, typePath, start, end, index,
                    mapDescriptor(descriptor, map), visible), map);
        }

        @Override
        public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
            super.visitFrame(type, numLocal, mapFrameTypes(local, map), numStack, mapFrameTypes(stack, map));
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            super.visitTypeInsn(opcode, mapType(type, map));
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            super.visitFieldInsn(opcode, mapInternal(owner, map), name, mapDescriptor(descriptor, map));
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            super.visitMethodInsn(opcode, mapInternal(owner, map), name, mapDescriptor(descriptor, map), isInterface);
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle,
                                           Object... bootstrapMethodArguments) {
            super.visitInvokeDynamicInsn(name, mapDescriptor(descriptor, map),
                    mapHandle(bootstrapMethodHandle, map), mapConstants(bootstrapMethodArguments, map));
        }

        @Override
        public void visitLdcInsn(Object value) {
            super.visitLdcInsn(mapConstant(value, map));
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            super.visitMultiANewArrayInsn(mapDescriptor(descriptor, map), numDimensions);
        }

        @Override
        public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
            super.visitTryCatchBlock(start, end, handler, mapType(type, map));
        }

        @Override
        public void visitLocalVariable(String name, String descriptor, String signature, Label start, Label end,
                                       int index) {
            super.visitLocalVariable(name, mapDescriptor(descriptor, map), mapSignature(signature, map),
                    start, end, index);
        }
    }

    private static AnnotationVisitor wrapAnnotation(AnnotationVisitor delegate, Map<String, String> map) {
        return delegate == null ? null : new RemapAnnotationVisitor(delegate, map);
    }

    private static final class RemapAnnotationVisitor extends AnnotationVisitor {

        private final Map<String, String> map;

        RemapAnnotationVisitor(AnnotationVisitor delegate, Map<String, String> map) {
            super(Opcodes.ASM9, delegate);
            this.map = map;
        }

        @Override
        public void visit(String name, Object value) {
            super.visit(name, mapConstant(value, map));
        }

        @Override
        public void visitEnum(String name, String descriptor, String value) {
            super.visitEnum(name, mapDescriptor(descriptor, map), value);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String name, String descriptor) {
            return wrapAnnotation(super.visitAnnotation(name, mapDescriptor(descriptor, map)), map);
        }

        @Override
        public AnnotationVisitor visitArray(String name) {
            return wrapAnnotation(super.visitArray(name), map);
        }
    }
}
