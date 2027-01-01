package lab.watt.hotreload.core.redefine.initfix;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Set;

/**
 * T0 零值等价过滤器（FR-INIT-02）。
 *
 * <p>字段无初值或初值按位等于类型默认零值时，存量实例字段本来就是零值，无需补丁：
 * {@code NOTHING_TO_PATCH} 零开销放行。按位判定排除 {@code -0.0f/-0.0d} 与 {@code NaN}
 * （它们按位非零，必须走切片回放）；遮蔽祖先字段不适用 T0（必须切片，第一阶段直接拒绝）。</p>
 */
final class InitFixZeroFilter {

    private InitFixZeroFilter() {
    }

    /**
     * T0 判定：字段初值是否按位等于默认零值。
     *
     * @param descriptor 字段描述符
     * @param constantValue 切片静态求值出的常量初值（无 ConstantValue 且构造器写入时的表达式值；可为 null）
     * @param hasWrite      是否在根构造器中出现 PUTFIELD（无写入即默认零值）
     */
    static boolean isZeroEquivalent(String descriptor, Object constantValue, boolean hasWrite) {
        if (constantValue == null) {
            // 无 ConstantValue 且未在根构造器写入 → 默认零值
            return !hasWrite;
        }
        return isBitZero(constantValue, descriptor);
    }

    /**
     * 按位零值判定（浮点排除 -0.0/NaN）。
     */
    static boolean isBitZero(Object value, String descriptor) {
        if (value == null) {
            return descriptor.startsWith("L") || descriptor.equals("[");
        }
        switch (descriptor) {
            case "I", "B", "S", "C" -> {
                return ((Number) value).intValue() == 0;
            }
            case "Z" -> {
                return Boolean.FALSE.equals(value);
            }
            case "J" -> {
                return ((Number) value).longValue() == 0L;
            }
            case "F" -> {
                // -0.0f 的 raw bits 为 0x80000000，NaN 非零，均不算零
                float v = ((Number) value).floatValue();
                return Float.floatToRawIntBits(v) == 0;
            }
            case "D" -> {
                double v = ((Number) value).doubleValue();
                return Double.doubleToRawLongBits(v) == 0L;
            }
            default -> {
                return false;
            }
        }
    }

    /**
     * 遮蔽检测：严格祖先类（父类链，不含自身）是否存在同名实例字段。
     * 只读已加载旧类的反射元数据（禁止 Class.forName 加载新类）。
     */
    static boolean shadowsAncestorField(Class<?> oldClass, String fieldName) {
        if (oldClass == null || fieldName == null) {
            return false;
        }
        for (Class<?> type = oldClass.getSuperclass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(fieldName);
                if (!Modifier.isStatic(field.getModifiers())) {
                    return true;
                }
            } catch (NoSuchFieldException ignored) {
                // 继续向祖先查找
            } catch (Throwable ignored) {
                return true; // 反射异常按遮蔽保守处理
            }
        }
        return false;
    }

    /**
     * 读取新字节中根构造器是否对字段出现 PUTFIELD（无 ConstantValue 场景）。
     */
    static boolean hasRootConstructorWrite(byte[] newBytes, String fieldName, String fieldDescriptor) {
        if (newBytes == null) {
            return false;
        }
        try {
            ClassReader reader = new ClassReader(newBytes);
            boolean[] found = new boolean[1];
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    if (!"<init>".equals(name)) {
                        return null;
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitFieldInsn(int opcode, String owner, String name,
                                                   String desc) {
                            if (opcode == Opcodes.PUTFIELD && fieldName.equals(name)
                                    && fieldDescriptor.equals(desc)) {
                                found[0] = true;
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return found[0];
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 字段是否有 ConstantValue 属性（编译期常量）。
     */
    static Object constantValueOf(byte[] newBytes, String fieldName, String fieldDescriptor) {
        if (newBytes == null) {
            return null;
        }
        try {
            ClassReader reader = new ClassReader(newBytes);
            Object[] result = new Object[1];
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public FieldVisitor visitField(int access, String name, String desc,
                                               String signature, Object constantValue) {
                    if (fieldName.equals(name) && fieldDescriptor.equals(desc)
                            && constantValue != null) {
                        result[0] = constantValue;
                    }
                    return null;
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return result[0];
        } catch (Throwable ignored) {
            return null;
        }
    }
}
