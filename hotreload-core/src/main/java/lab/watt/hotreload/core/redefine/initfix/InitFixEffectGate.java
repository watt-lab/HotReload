package lab.watt.hotreload.core.redefine.initfix;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 效应安全门（FR-INIT-04）：对切片指令做表驱动判决，保守默认拒绝。
 *
 * <p>白名单集中维护（{@link #ALLOWED_STATIC_CALLS}/{@link #ALLOWED_INSTANCE_CALLS}/
 * {@link #ALLOWED_CONSTRUCTORS}），正反例单测覆盖"去掉 gate 必须变红"的变异语义。
 * 黑名单（时间/随机/UUID/环境/反射/IO/线程/日志/进程/ThreadLocal 等）单独识别并给出原因。</p>
 */
final class InitFixEffectGate {

    private InitFixEffectGate() {
    }

    /** owner/name/desc 精确匹配的纯静态方法白名单。 */
    private static final Set<String> ALLOWED_STATIC_CALLS = Set.of(
            "java/util/Objects.requireNonNull(Ljava/lang/Object;)Ljava/lang/Object;",
            "java/util/Objects.requireNonNullElse(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;",
            "java/lang/String.valueOf(Z)Ljava/lang/String;",
            "java/lang/String.valueOf(I)Ljava/lang/String;",
            "java/lang/String.valueOf(J)Ljava/lang/String;",
            "java/lang/String.valueOf(F)Ljava/lang/String;",
            "java/lang/String.valueOf(D)Ljava/lang/String;",
            "java/lang/String.valueOf(C)Ljava/lang/String;",
            "java/lang/String.valueOf(Ljava/lang/Object;)Ljava/lang/String;",
            "java/lang/Integer.valueOf(I)Ljava/lang/Integer;",
            "java/lang/Integer.valueOf(Ljava/lang/String;)Ljava/lang/Integer;",
            "java/lang/Integer.parseInt(Ljava/lang/String;)I",
            "java/lang/Integer.parseInt(Ljava/lang/String;I)I",
            "java/lang/Integer.toString(I)Ljava/lang/String;",
            "java/lang/Integer.toHexString(I)Ljava/lang/String;",
            "java/lang/Long.valueOf(J)Ljava/lang/Long;",
            "java/lang/Long.valueOf(Ljava/lang/String;)Ljava/lang/Long;",
            "java/lang/Long.parseLong(Ljava/lang/String;)J",
            "java/lang/Long.parseLong(Ljava/lang/String;I)J",
            "java/lang/Long.toString(J)Ljava/lang/String;",
            "java/lang/Short.valueOf(S)Ljava/lang/Short;",
            "java/lang/Short.valueOf(Ljava/lang/String;)Ljava/lang/Short;",
            "java/lang/Short.parseShort(Ljava/lang/String;)S",
            "java/lang/Byte.valueOf(B)Ljava/lang/Byte;",
            "java/lang/Byte.valueOf(Ljava/lang/String;)Ljava/lang/Byte;",
            "java/lang/Byte.parseByte(Ljava/lang/String;)B",
            "java/lang/Character.valueOf(C)Ljava/lang/Character;",
            "java/lang/Character.toString(C)Ljava/lang/String;",
            "java/lang/Boolean.valueOf(Z)Ljava/lang/Boolean;",
            "java/lang/Boolean.toString(Z)Ljava/lang/String;",
            "java/lang/Float.valueOf(F)Ljava/lang/Float;",
            "java/lang/Double.valueOf(D)Ljava/lang/Double;",
            "java/lang/Math.abs(I)I",
            "java/lang/Math.abs(J)J",
            "java/lang/Math.abs(F)F",
            "java/lang/Math.abs(D)D",
            "java/lang/Math.max(II)I",
            "java/lang/Math.min(II)I",
            "java/lang/Math.max(JJ)J",
            "java/lang/Math.min(JJ)J",
            "java/lang/Math.sqrt(D)D",
            "java/lang/Math.floor(D)D",
            "java/lang/Math.ceil(D)D",
            "java/lang/Math.round(D)J",
            "java/lang/Math.round(F)I",
            "java/lang/Math.pow(DD)D",
            "java/lang/Math.cbrt(D)D",
            "java/lang/Math.exp(D)D",
            "java/lang/Math.log(D)D",
            "java/util/Arrays.asList([Ljava/lang/Object;)Ljava/util/List;"
    );

    /** owner/name 匹配（任意重载）的不可变工厂白名单。 */
    private static final Set<String> PURE_FACTORY_METHODS = Set.of(
            "java/util/List.of",
            "java/util/Set.of",
            "java/util/Map.of",
            "java/util/Collections.emptyList",
            "java/util/Collections.emptySet",
            "java/util/Collections.emptyMap",
            "java/util/Collections.emptyIterator",
            "java/util/Collections.emptyEnumeration"
    );

    /** owner/name/desc 精确匹配的纯实例方法白名单（receiver 为不可变 String）。 */
    private static final Set<String> ALLOWED_INSTANCE_CALLS = Set.of(
            "java/lang/String.length()I",
            "java/lang/String.isEmpty()Z",
            "java/lang/String.charAt(I)C",
            "java/lang/String.substring(I)Ljava/lang/String;",
            "java/lang/String.substring(II)Ljava/lang/String;",
            "java/lang/String.trim()Ljava/lang/String;",
            "java/lang/String.strip()Ljava/lang/String;",
            "java/lang/String.stripLeading()Ljava/lang/String;",
            "java/lang/String.stripTrailing()Ljava/lang/String;",
            "java/lang/String.toLowerCase(Ljava/util/Locale;)Ljava/lang/String;",
            "java/lang/String.toUpperCase(Ljava/util/Locale;)Ljava/lang/String;",
            "java/lang/String.concat(Ljava/lang/String;)Ljava/lang/String;",
            "java/lang/String.replace(C C)C",
            "java/lang/String.replace(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Ljava/lang/String;",
            "java/lang/String.toString()Ljava/lang/String;",
            "java/lang/String.intern()Ljava/lang/String;"
    );

    /** owner/name 匹配（任意重载）的 StringBuilder 受控变异方法（receiver 必须来自切片内 NEW）。 */
    private static final Set<String> STRING_BUILDER_MUTATORS = Set.of(
            "java/lang/StringBuilder.append",
            "java/lang/StringBuilder.toString"
    );

    /** 白名单构造器（owner/name/desc 精确匹配；receiver 必须来自切片内 NEW）。 */
    private static final Set<String> ALLOWED_CONSTRUCTORS = Set.of(
            "java/lang/StringBuilder.<init>()V",
            "java/lang/StringBuilder.<init>(I)V",
            "java/lang/StringBuilder.<init>(Ljava/lang/String;)V",
            "java/lang/StringBuilder.<init>(Ljava/lang/CharSequence;)V",
            "java/util/ArrayList.<init>()V",
            "java/util/ArrayList.<init>(I)V",
            "java/util/LinkedList.<init>()V",
            "java/util/HashMap.<init>()V",
            "java/util/HashSet.<init>()V",
            "java/util/LinkedHashSet.<init>()V",
            "java/util/LinkedHashMap.<init>()V",
            "java/util/TreeMap.<init>()V",
            "java/util/TreeSet.<init>()V"
    );

    /** 黑名单 owner 前缀（给出具体拒绝原因）。 */
    private static final Set<String> BLACKLISTED_OWNERS = Set.of(
            "java/lang/System",
            "java/lang/Thread",
            "java/lang/Runtime",
            "java/lang/ProcessBuilder",
            "java/lang/reflect",
            "java/lang/invoke",
            "java/util/Random",
            "java/util/UUID",
            "java/time",
            "java/io",
            "java/nio",
            "java/lang/ClassLoader",
            "org/slf4j",
            "org/apache/logging",
            "java/util/logging",
            "java/lang/Process",
            "javax/sql",
            "java/sql"
    );

    private static final Set<String> BLACKLISTED_NAMES = Set.of(
            "currentTimeMillis",
            "nanoTime",
            "getProperty",
            "getenv",
            "getPropertyNames",
            "getSecurityManager",
            "forName",
            "invoke",
            "methodHandles",
            "logger",
            "getLogger"
    );

    /**
     * 对切片指令整体校验；返回 {@code null} 表示通过，否则返回拒绝原因。
     *
     * @param internalName 宿主类内部名
     * @param nestMembers  NestMembers 属性中的 nestmate 内部名集合
     * @param oldClass     已加载旧类（用于静态常量解析与祖先访问判断）
     * @param loader       类加载器（读 nestmate/祖先字节）
     */
    static String checkSlice(Iterable<AbstractInsnNode> instructions, String internalName,
                              Set<String> nestMembers, Class<?> oldClass, ClassLoader loader) {
        for (AbstractInsnNode insn : instructions) {
            String reason = checkInstruction(insn, internalName, nestMembers, oldClass, loader);
            if (reason != null) {
                return reason;
            }
        }
        return null;
    }

    private static String checkInstruction(AbstractInsnNode insn, String internalName,
                                           Set<String> nestMembers, Class<?> oldClass, ClassLoader loader) {
        if (insn instanceof MethodInsnNode call) {
            return checkCall(call, internalName);
        }
        if (insn instanceof FieldInsnNode fieldInsn) {
            if (fieldInsn.getOpcode() == Opcodes.GETSTATIC) {
                return checkGetStatic(fieldInsn, oldClass);
            }
            if (fieldInsn.getOpcode() == Opcodes.GETFIELD) {
                return checkGetField(fieldInsn, internalName, nestMembers, loader);
            }
            // 切片内不应出现 PUTSTATIC/PUTFIELD（PUTFIELD 已由提取器排除）
            return "slice contains field write";
        }
        return switch (insn.getOpcode()) {
            case Opcodes.MONITORENTER, Opcodes.MONITOREXIT, Opcodes.ATHROW,
                 Opcodes.AALOAD, Opcodes.IALOAD, Opcodes.LASTORE, Opcodes.AASTORE,
                 Opcodes.ANEWARRAY, Opcodes.NEWARRAY, Opcodes.MULTIANEWARRAY,
                 Opcodes.RET, Opcodes.LOOKUPSWITCH, Opcodes.TABLESWITCH,
                 Opcodes.JSR, Opcodes.IFNONNULL, Opcodes.IFNULL, Opcodes.IFEQ, Opcodes.IFNE,
                 Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE,
                 Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
                 Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE,
                 Opcodes.GOTO -> "slice contains forbidden opcode " + insn.getOpcode();
            default -> null;
        };
    }

    private static String checkCall(MethodInsnNode call, String internalName) {
        String owner = call.owner;
        String name = call.name;
        String desc = call.desc;
        String key = owner + "." + name + desc;
        if (BLACKLISTED_OWNERS.stream().anyMatch(owner::startsWith)
                || BLACKLISTED_NAMES.contains(name)) {
            return "blacklisted call: " + key;
        }
        int opcode = call.getOpcode();
        if (opcode == Opcodes.INVOKESTATIC) {
            if (ALLOWED_STATIC_CALLS.contains(key) || PURE_FACTORY_METHODS.contains(owner + "." + name)) {
                return null;
            }
            return "non-whitelisted static call: " + key;
        }
        if (opcode == Opcodes.INVOKESPECIAL) {
            if ("<init>".equals(name)) {
                if (ALLOWED_CONSTRUCTORS.contains(key)) {
                    return null;
                }
                // super()/this() 构造器调用由提取器单独处理
                if (owner.equals(internalName)) {
                    return null;
                }
                return "non-whitelisted constructor: " + key;
            }
            return "non-whitelisted special call: " + key;
        }
        if (opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE) {
            if (ALLOWED_INSTANCE_CALLS.contains(key)) {
                return null;
            }
            if (STRING_BUILDER_MUTATORS.contains(owner + "." + name)
                    && "java/lang/StringBuilder".equals(owner)) {
                return null;
            }
            if ("java/lang/Object".equals(owner) && "toString".equals(name)
                    && "()Ljava/lang/String;".equals(desc)) {
                return "Object.toString not whitelisted by default";
            }
            return "non-whitelisted virtual call: " + key;
        }
        return "unknown invocation opcode: " + opcode;
    }

    /**
     * GETSTATIC：仅允许可解析的 static final 常量（窄白名单，兼容既有行为）。
     */
    private static String checkGetStatic(FieldInsnNode fieldInsn, Class<?> oldClass) {
        Object resolved = resolveStaticConstant(fieldInsn.owner, fieldInsn.name, oldClass);
        return resolved == null ? "non-constant static field read: " + fieldInsn.owner + "." + fieldInsn.name : null;
    }

    /** 静态调用白名单判定（提取器符号模拟使用）。 */
    static boolean isAllowedStaticCall(String owner, String name, String desc) {
        String key = owner + "." + name + desc;
        return ALLOWED_STATIC_CALLS.contains(key) || PURE_FACTORY_METHODS.contains(owner + "." + name);
    }

    /** 实例调用白名单判定（String 纯方法；StringBuilder 由 receiver NEW 约束单独放行）。 */
    static boolean isAllowedInstanceCall(String owner, String name, String desc) {
        return ALLOWED_INSTANCE_CALLS.contains(owner + "." + name + desc);
    }

    /** 构造器白名单判定（receiver 必须来自切片内 NEW）。 */
    static boolean isAllowedConstructor(String owner, String desc) {
        return ALLOWED_CONSTRUCTORS.contains(owner + ".<init>" + desc);
    }

    /**
     * GETFIELD：只允许宿主自身 / nestmate / 祖先链上的可访问字段；跨包 protected 无法证明时拒绝。
     */
    private static String checkGetField(FieldInsnNode fieldInsn, String internalName,
                                         Set<String> nestMembers, ClassLoader loader) {
        String owner = fieldInsn.owner;
        if (owner.equals(internalName) || nestMembers.contains(owner)) {
            return null;
        }
        // 祖先链上的字段：需要证明可访问（public/protected，且包级私有需同包）
        if (isAncestorOf(owner, internalName, loader)) {
            return ancestorFieldAccessible(owner, fieldInsn.name, internalName, loader);
        }
        return "field read on non-ancestor external class: " + owner + "." + fieldInsn.name;
    }

    private static boolean isAncestorOf(String candidate, String internalName, ClassLoader loader) {
        String current = internalName;
        Set<String> visited = new LinkedHashSet<>();
        while (current != null && visited.add(current)) {
            if (current.equals(candidate)) {
                return true;
            }
            byte[] bytes = readClassBytes(current, loader);
            if (bytes == null) {
                return false;
            }
            current = parseSuperName(bytes);
        }
        return false;
    }

    private static String ancestorFieldAccessible(String owner, String fieldName,
                                                  String internalName, ClassLoader loader) {
        byte[] bytes = readClassBytes(owner, loader);
        if (bytes == null) {
            return "cannot read ancestor class bytes: " + owner;
        }
        int[] access = new int[1];
        boolean[] found = new boolean[1];
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public FieldVisitor visitField(int fieldAccess, String name, String desc,
                                           String signature, Object value) {
                if (fieldName.equals(name)) {
                    access[0] = fieldAccess;
                    found[0] = true;
                }
                return null;
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES | ClassReader.SKIP_CODE);
        if (!found[0]) {
            return "ancestor field not found: " + owner + "." + fieldName;
        }
        if ((access[0] & Opcodes.ACC_PUBLIC) != 0) {
            return null;
        }
        if ((access[0] & Opcodes.ACC_PROTECTED) != 0) {
            String ownerPkg = packageOf(owner);
            String hostPkg = packageOf(internalName);
            return ownerPkg.equals(hostPkg) ? null : "protected cross-package field read: " + owner + "." + fieldName;
        }
        String ownerPkg = packageOf(owner);
        String hostPkg = packageOf(internalName);
        return ownerPkg.equals(hostPkg) ? null : "package-private cross-package field read: " + owner + "." + fieldName;
    }

    static Object resolveStaticConstant(String owner, String name, Class<?> oldClass) {
        try {
            ClassLoader loader = oldClass != null ? oldClass.getClassLoader() : null;
            Class<?> ownerClass = classForInternalName(owner, loader);
            if (ownerClass == null) {
                return null;
            }
            Field field = null;
            for (Class<?> type = ownerClass; type != null; type = type.getSuperclass()) {
                try {
                    field = type.getDeclaredField(name);
                    break;
                } catch (NoSuchFieldException ignored) {
                    // 继续向父类查找
                }
            }
            if (field == null || !Modifier.isStatic(field.getModifiers())
                    || !Modifier.isFinal(field.getModifiers())) {
                return null;
            }
            try {
                field.setAccessible(true);
            } catch (Throwable ignored) {
                // public 字段可能无需 setAccessible
            }
            return field.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] readClassBytes(String internalName, ClassLoader loader) {
        if (internalName == null || loader == null) {
            return null;
        }
        try (java.io.InputStream in = loader.getResourceAsStream(internalName + ".class")) {
            if (in == null) {
                return null;
            }
            return in.readAllBytes();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 按内部名解析已引用类的 Class 元数据（不初始化，避免 {@code <clinit>} 副作用；
     * 与既有静态常量解析行为一致，仅用于解析白名单内 static final 常量）。
     */
    private static Class<?> classForInternalName(String internalName, ClassLoader loader) {
        String dotted = internalName.replace('/', '.');
        ClassLoader effective = loader != null ? loader : InitFixEffectGate.class.getClassLoader();
        if (effective == null) {
            try {
                return Class.forName(dotted, false, null);
            } catch (Throwable ignored) {
                return null;
            }
        }
        try {
            return Class.forName(dotted, false, effective);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String parseSuperName(byte[] bytes) {
        try {
            String[] name = new String[1];
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String className, String signature,
                                  String superName, String[] interfaces) {
                    name[0] = superName;
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES | ClassReader.SKIP_CODE);
            return name[0];
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String packageOf(String internalName) {
        int index = internalName.lastIndexOf('/');
        return index < 0 ? "" : internalName.substring(0, index);
    }
}
