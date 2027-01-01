package lab.watt.hotreload.core.redefine.offset;

import lab.watt.hotreload.core.HotReloadLog;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 偏移持有者扫描器（WS-D / Phase 2，T301）。
 *
 * <p>用 ASM 扫描已加载类的字节码，识别三类“缓存字段偏移”的持有者：</p>
 * <ol>
 *   <li>VarHandle：{@code MethodHandles.Lookup.findVarHandle} / {@code unreflectVarHandle} /
 *       {@code ConstantBootstraps.fieldVarHandle}（字节码常量/引导参数）。</li>
 *   <li>Atomic*FieldUpdater.newUpdater。</li>
 *   <li>{@code sun.misc.Unsafe.objectFieldOffset(Field)} + 同方法内 {@code Class.getDeclaredField/getField}
 *       解析出的字段常量。</li>
 * </ol>
 *
 * <p>排除 {@code Field.get/set}、{@code MethodHandle} getter/setter（自愈访问，不记）。
 * 扫描范围：所有已加载且字节可读的非 JDK 类；任一已加载非 JDK 类字节不可读/解析失败则
 * {@link OffsetBindingIndex#isScanComplete()} 置 false（严格模式下 fail-closed）。</p>
 */
public final class OffsetScanner {

    private OffsetScanner() {
    }

    /**
     * 扫描全部已加载非 JDK 类，构建偏移绑定索引。
     *
     * @param loaded      全部已加载类
     * @param loadedBytes 内部名 → 旧字节（可读部分）；为空时尝试按类加载器资源读取
     */
    public static OffsetBindingIndex scan(Class<?>[] loaded, Map<String, byte[]> loadedBytes) {
        OffsetBindingIndex index = new OffsetBindingIndex();
        boolean complete = true;
        if (loaded != null) {
            for (Class<?> cls : loaded) {
                if (cls == null || isStandardLibrary(cls.getName())) {
                    continue;
                }
                String internal = cls.getName().replace('.', '/');
                byte[] bytes = loadedBytes == null ? null : loadedBytes.get(internal);
                if (bytes == null) {
                    bytes = readBytes(cls);
                }
                if (bytes == null) {
                    complete = false;
                    HotReloadLog.debug("[offset] unreadable class bytes for " + internal);
                    continue;
                }
                try {
                    scanClass(internal, bytes, index);
                } catch (Throwable t) {
                    complete = false;
                    HotReloadLog.debug("[offset] failed to scan " + internal + ": " + t);
                }
            }
        }
        index.markScanComplete(complete);
        return index;
    }

    private static void scanClass(String internal, byte[] bytes, OffsetBindingIndex index) {
        ClassReader reader = new ClassReader(bytes);
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String signature,
                                             String[] exceptions) {
                return new OffsetMethodVisitor(internal, name + desc, index);
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }

    /** 跟踪单个方法内的 LDC 常量与目标调用，识别偏移持有者。 */
    private static final class OffsetMethodVisitor extends MethodVisitor {
        private final String holder;
        private final String method;
        private final OffsetBindingIndex index;

        private final List<Object> ldcHistory = new ArrayList<>();
        private String lastClassLdc;
        private String lastStringLdc;
        private String pendingFieldOwner;
        private String pendingFieldName;

        OffsetMethodVisitor(String holder, String method, OffsetBindingIndex index) {
            super(Opcodes.ASM9);
            this.holder = holder;
            this.method = method;
            this.index = index;
        }

        @Override
        public void visitLdcInsn(Object cst) {
            if (cst instanceof Type type) {
                lastClassLdc = classInternalName(type);
                rememberLdc(type);
            } else if (cst instanceof String string) {
                lastStringLdc = string;
                rememberLdc(string);
            }
            // ConstantDynamic 的引导参数在 ASM 9.8 下不便直接取；fieldVarHandle 主要经 invokedynamic 引导，
            // 由 visitInvokeDynamicInsn 覆盖，这里不重复处理。
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String desc, Handle bsm, Object... bsmArgs) {
            handleConstantDynamic(bsm, bsmArgs);
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean itf) {
            if (isFindVarHandle(owner, name)) {
                String[] args = resolveForwardArgs();
                index.add(holder, args[0], args[1], OffsetBindingIndex.Kind.VAR_HANDLE, method);
            } else if (isUnreflectVarHandle(owner, name)) {
                if (pendingFieldOwner != null) {
                    index.add(holder, pendingFieldOwner, pendingFieldName, OffsetBindingIndex.Kind.VAR_HANDLE, method);
                } else {
                    index.addWildcard(holder, OffsetBindingIndex.Kind.VAR_HANDLE, method);
                }
            } else if (isNewUpdater(owner, name)) {
                String[] args = resolveForwardArgs();
                index.add(holder, args[0], args[1], OffsetBindingIndex.Kind.ATOMIC_FIELD_UPDATER, method);
            } else if (isObjectFieldOffset(owner, name)) {
                if (pendingFieldOwner != null) {
                    index.add(holder, pendingFieldOwner, pendingFieldName, OffsetBindingIndex.Kind.UNSAFE_OFFSET, method);
                } else {
                    index.addWildcard(holder, OffsetBindingIndex.Kind.UNSAFE_OFFSET, method);
                }
            } else if (isFieldLookup(owner, name)) {
                pendingFieldOwner = lastClassLdc;
                pendingFieldName = lastStringLdc;
            }
            // Field.get/set、MethodHandle getter/setter 自愈，不记录（自然不命中）
        }

        /** 从最近的 LDC 窗口中按前向扫描取出第一个 Class（owner）与第一个 String（fieldName）。 */
        private String[] resolveForwardArgs() {
            String owner = null;
            String name = null;
            int start = Math.max(0, ldcHistory.size() - 3);
            for (int i = start; i < ldcHistory.size(); i++) {
                Object o = ldcHistory.get(i);
                if (o instanceof Type type && owner == null) {
                    owner = classInternalName(type);
                } else if (o instanceof String string && name == null) {
                    name = string;
                }
            }
            return new String[]{owner, name};
        }

        private void rememberLdc(Object value) {
            ldcHistory.add(value);
            if (ldcHistory.size() > 8) {
                ldcHistory.remove(0);
            }
        }

        private void handleConstantDynamic(Handle bsm, Object[] bsmArgs) {
            if (bsm == null || bsmArgs == null) {
                return;
            }
            if (!"fieldVarHandle".equals(bsm.getName())
                    || !"java/lang/invoke/ConstantBootstraps".equals(bsm.getOwner())) {
                return;
            }
            // 引导参数：[Class targetOwner, String fieldName, Class fieldType]
            String target = null;
            String fieldName = null;
            if (bsmArgs.length >= 1 && bsmArgs[0] instanceof Type type) {
                target = classInternalName(type);
            }
            if (bsmArgs.length >= 2 && bsmArgs[1] instanceof String string) {
                fieldName = string;
            }
            if (target != null && fieldName != null) {
                index.add(holder, target, fieldName, OffsetBindingIndex.Kind.VAR_HANDLE, method);
            } else {
                index.addWildcard(holder, OffsetBindingIndex.Kind.VAR_HANDLE, method);
            }
        }

        private static boolean isFindVarHandle(String owner, String name) {
            return "findVarHandle".equals(name)
                    && ("java/lang/invoke/MethodHandles$Lookup".equals(owner)
                        || "java/lang/invoke/MethodHandles".equals(owner));
        }

        private static boolean isUnreflectVarHandle(String owner, String name) {
            return "unreflectVarHandle".equals(name) && owner != null && owner.contains("MethodHandles");
        }

        private static boolean isNewUpdater(String owner, String name) {
            if (!"newUpdater".equals(name)) {
                return false;
            }
            return "java/util/concurrent/atomic/AtomicIntegerFieldUpdater".equals(owner)
                    || "java/util/concurrent/atomic/AtomicLongFieldUpdater".equals(owner)
                    || "java/util/concurrent/atomic/AtomicReferenceFieldUpdater".equals(owner);
        }

        private static boolean isObjectFieldOffset(String owner, String name) {
            return "objectFieldOffset".equals(name) && "sun/misc/Unsafe".equals(owner);
        }

        private static boolean isFieldLookup(String owner, String name) {
            return "java/lang/Class".equals(owner)
                    && ("getDeclaredField".equals(name) || "getField".equals(name));
        }
    }

    private static String classInternalName(Type type) {
        int sort = type.getSort();
        if (sort == Type.OBJECT) {
            return type.getInternalName();
        }
        if (sort == Type.ARRAY) {
            Type element = type.getElementType();
            return classInternalName(element);
        }
        // Type.CLASS 等
        return type.getClassName().replace('.', '/');
    }

    private static boolean isStandardLibrary(String name) {
        return name.startsWith("java.") || name.startsWith("javax.") || name.startsWith("jdk.")
                || name.startsWith("sun.") || name.startsWith("com.sun.");
    }

    private static byte[] readBytes(Class<?> cls) {
        ClassLoader loader = cls.getClassLoader();
        if (loader == null) {
            return null;
        }
        String name = cls.getName().replace('.', '/') + ".class";
        try (InputStream in = loader.getResourceAsStream(name)) {
            if (in == null) {
                return null;
            }
            return in.readAllBytes();
        } catch (Throwable t) {
            return null;
        }
    }
}
