package lab.watt.hotreload.core.redefine.initfix;

import lab.watt.hotreload.core.HotReloadLog;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 补丁发射（FR-INIT-07）：为每个放行字段生成隐藏 nestmate 伴生类静态方法
 * {@code init$&lt;field&gt;(Host)}，方法边界即异常边界（由驱动隔离）。
 *
 * <p>通过 {@code MethodHandles.privateLookupIn(host, lookup).defineHiddenClass(bytes, true,
 * ClassOption.NESTMATE)} 定义；Nestmate 直接访问 Host 的 private 字段/方法。隐藏类失败
 * 降级为字段拒绝并记录，不影响其他字段。缓存按 Class 弱键 + (field, fingerprint)。</p>
 */
public final class InitFixPatchEmitter {

    /** 单个字段的补丁句柄。 */
    record PatchHandle(Class<?> patchClass, Method method, InitFixSlice slice) {
    }

    /** 补丁发射结果：成功句柄或失败原因（降级记录，不影响其他字段）。 */
    record EmitterResult(PatchHandle handle, String failure) {
        boolean ok() {
            return handle != null;
        }

        static EmitterResult success(PatchHandle handle) {
            return new EmitterResult(handle, null);
        }

        static EmitterResult failure(String reason) {
            return new EmitterResult(null, reason);
        }
    }

    private InitFixPatchEmitter() {
    }

    private static final Map<Class<?>, Map<String, PatchHandle>> PATCH_CACHE = new WeakHashMap<>();

    /**
     * 生成补丁字节（隐藏伴生类），供驱动按需定义隐藏类。
     */
    static byte[] buildPatchClassBytes(ClassNode hostNode, InitFixSlice slice,
                                        String fieldName, String fieldDescriptor) {
        String internalName = hostNode.name + "$$HotReloadInitPatch";
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(hostNode.version, Opcodes.ACC_SYNTHETIC | Opcodes.ACC_FINAL,
                internalName, null, "java/lang/Object", null);
        String methodName = "init$" + sanitize(fieldName);
        String methodDescriptor = "(L" + internalHostName(hostNode) + ";)Ljava/lang/Object;";
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                methodName, methodDescriptor, null, null);
        method.visitCode();
        // 切片指令序列已包含完整的栈操作：GETFIELD 的 receiver ALOAD 0 与参数回溯改写产生的
        // ALOAD 0 均在切片内（方案 A），无需在此处额外补 ALOAD 0。local 0 即 Host receiver 参数。
        emitSlice(method, slice, internalHostName(hostNode), fieldDescriptor);
        boxAndReturn(method, fieldDescriptor);
        method.visitMaxs(4, 1);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /**
     * 获取（或定义）字段补丁句柄；失败降级返回 failure，不影响其他字段。
     */
    static EmitterResult prepare(Class<?> hostClass, InitFixSlice slice, String fieldName,
                                  String fieldDescriptor, ClassNode hostNode) {
        String cacheKey = fieldName + "/" + slice.fingerprint();
        synchronized (PATCH_CACHE) {
            Map<String, PatchHandle> byClass = PATCH_CACHE.computeIfAbsent(hostClass,
                    key -> new HashMap<>());
            PatchHandle cached = byClass.get(cacheKey);
            if (cached != null) {
                return EmitterResult.success(cached);
            }
        }
        try {
            byte[] bytes = buildPatchClassBytes(hostNode, slice, fieldName, fieldDescriptor);
            Class<?> patchClass = defineHiddenClass(hostClass, bytes);
            Method method = patchClass.getDeclaredMethod("init$" + sanitize(fieldName), hostClass);
            method.setAccessible(true);
            PatchHandle handle = new PatchHandle(patchClass, method, slice);
            synchronized (PATCH_CACHE) {
                PATCH_CACHE.computeIfAbsent(hostClass, key -> new HashMap<>())
                        .put(cacheKey, handle);
            }
            return EmitterResult.success(handle);
        } catch (Throwable t) {
            HotReloadLog.warn("[INITFIX] hidden class failed for " + hostClass.getName()
                    + "." + fieldName + ": " + t);
            return EmitterResult.failure(t.toString());
        }
    }

    /**
     * 定义隐藏 nestmate 伴生类（NESTMATE 直接访问 Host private 字段）。
     * 需与 Host 同模块（生产环境 agent 与目标类同应用类加载器时成立）；
     * 跨模块/受限环境失败时由 {@link #prepare} 降级为字段拒绝并记录，不影响其他字段。
     */
    private static Class<?> defineHiddenClass(Class<?> hostClass, byte[] bytes) throws Throwable {
        MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(hostClass,
                MethodHandles.lookup());
        return lookup.defineHiddenClass(bytes, true,
                MethodHandles.Lookup.ClassOption.NESTMATE).lookupClass();
    }

    /** 输出切片指令（参数回溯已在提取期改写）。 */
    private static void emitSlice(MethodVisitor method, InitFixSlice slice,
                                   String internalHostName, String fieldDescriptor) {
        for (AbstractInsnNode insn : slice.instructions()) {
            if (insn instanceof VarInsnNode varInsn) {
                method.visitVarInsn(varInsn.getOpcode(), varInsn.var);
            } else if (insn instanceof IntInsnNode intInsn) {
                method.visitIntInsn(intInsn.getOpcode(), intInsn.operand);
            } else if (insn instanceof LdcInsnNode ldc) {
                method.visitLdcInsn(ldc.cst);
            } else if (insn instanceof FieldInsnNode fieldInsn) {
                method.visitFieldInsn(fieldInsn.getOpcode(), fieldInsn.owner,
                        fieldInsn.name, fieldInsn.desc);
            } else if (insn instanceof MethodInsnNode call) {
                method.visitMethodInsn(call.getOpcode(), call.owner, call.name,
                        call.desc, call.itf);
            } else if (insn instanceof TypeInsnNode typeInsn) {
                method.visitTypeInsn(typeInsn.getOpcode(), typeInsn.desc);
            } else if (insn instanceof InsnNode plain) {
                method.visitInsn(plain.getOpcode());
            } else {
                insn.accept(method);
            }
        }
    }

    /** 按字段描述符装箱并返回（基本类型调 valueOf；引用直接 ARETURN）。 */
    private static void boxAndReturn(MethodVisitor method, String descriptor) {
        switch (descriptor) {
            case "I" -> {
                method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer",
                        "valueOf", "(I)Ljava/lang/Integer;", false);
                method.visitInsn(Opcodes.ARETURN);
            }
            case "Z" -> {
                method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Boolean",
                        "valueOf", "(Z)Ljava/lang/Boolean;", false);
                method.visitInsn(Opcodes.ARETURN);
            }
            case "J" -> {
                method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Long",
                        "valueOf", "(J)Ljava/lang/Long;", false);
                method.visitInsn(Opcodes.ARETURN);
            }
            case "F" -> {
                method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Float",
                        "valueOf", "(F)Ljava/lang/Float;", false);
                method.visitInsn(Opcodes.ARETURN);
            }
            case "D" -> {
                method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Double",
                        "valueOf", "(D)Ljava/lang/Double;", false);
                method.visitInsn(Opcodes.ARETURN);
            }
            case "C" -> {
                method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Character",
                        "valueOf", "(C)Ljava/lang/Character;", false);
                method.visitInsn(Opcodes.ARETURN);
            }
            case "B" -> {
                method.visitInsn(Opcodes.I2B);
                method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Byte",
                        "valueOf", "(B)Ljava/lang/Byte;", false);
                method.visitInsn(Opcodes.ARETURN);
            }
            case "S" -> {
                method.visitInsn(Opcodes.I2S);
                method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Short",
                        "valueOf", "(S)Ljava/lang/Short;", false);
                method.visitInsn(Opcodes.ARETURN);
            }
            default -> method.visitInsn(Opcodes.ARETURN);
        }
    }

    /** patch 类的方法签名使用宿主内部名（去斜杠为点的宿主名）。 */
    private static String internalHostName(ClassNode hostNode) {
        return hostNode.name;
    }

    private static String sanitize(String fieldName) {
        StringBuilder builder = new StringBuilder(fieldName.length());
        for (int i = 0; i < fieldName.length(); i++) {
            char c = fieldName.charAt(i);
            builder.append(Character.isJavaIdentifierPart(c) ? c : '_');
        }
        return builder.toString();
    }

    /** 清空某宿主类的补丁缓存（测试用）。 */
    static void clearCache(Class<?> hostClass) {
        synchronized (PATCH_CACHE) {
            PATCH_CACHE.remove(hostClass);
        }
    }

    /** 当前缓存条目数（测试用）。 */
    static int cacheSize(Class<?> hostClass) {
        synchronized (PATCH_CACHE) {
            Map<String, PatchHandle> byClass = PATCH_CACHE.get(hostClass);
            return byClass == null ? 0 : byClass.size();
        }
    }
}
