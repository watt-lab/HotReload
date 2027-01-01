package lab.watt.hotreload.core.redefine.offset;

import lab.watt.hotreload.core.HotReloadLog;
import lab.watt.hotreload.core.redefine.safety.ClassStructureDiff;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 布局预测器（WS-D / Phase 2，T302；P3 增强：预测已加载子孙类多级偏移漂移）。
 *
 * <p>用 {@link EphemeralClassLoader} 临时加载：变更类（新字节）、已加载子孙类（旧字节），
 * 以及目标类族整条非 JDK 祖先链（旧字节，避免包级私有父类因运行时包不同抛
 * {@link IllegalAccessError}）。通过 {@code sun.misc.Unsafe.objectFieldOffset} 计算
 * 每个受影响实例字段在旧/新布局下的偏移，识别偏移漂移的字段。全程不触发用户
 * {@code <clinit>}（仅 defineClass + getDeclaredField + getSuperclass +
 * objectFieldOffset，均不初始化）。</p>
 *
 * <p>预测范围（P3 增强后）：变更类自身字段、已加载子孙类自身声明字段、沿父类链
 * 继承的实例字段；每个字段解析其实际声明类（declaring class）。旧偏移取 live
 * 类（重定义前布局），新偏移取临时加载器中对应声明类的偏移。</p>
 *
 * <p>预测失败（字节缺失/定义失败/反射异常）返回 {@link Prediction#success() == false}
 * 与原因；无法预测的类（动态代理/hidden/lambda/字节不可读/跨 Loader 等）记入
 * {@link Prediction#unpredictedClasses()}，由调用方按 fail-closed 策略判决，
 * <b>不得当成"无漂移"放行</b>。</p>
 */
public final class LayoutPredictor {

    private static final Object UNSAFE;
    private static final Method OBJECT_FIELD_OFFSET;

    static {
        Object unsafe = null;
        Method objectFieldOffset = null;
        try {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            unsafe = theUnsafe.get(null);
            objectFieldOffset = unsafeClass.getMethod("objectFieldOffset", Field.class);
        } catch (Throwable t) {
            HotReloadLog.debug("[offset] sun.misc.Unsafe unavailable: " + t);
        }
        UNSAFE = unsafe;
        OBJECT_FIELD_OFFSET = objectFieldOffset;
    }

    private LayoutPredictor() {
    }

    /**
     * 预测结果：success=true 时 offsetsByField/driftedFields 对可预测部分有效。
     *
     * @param driftedFieldOwners 漂移字段名 → 实际声明类内部名（继承字段漂移时声明类
     *                           可能不是变更类；同名字段遮蔽时多个声明类以 ";" 合并），
     *                           供门按 (变更类, field) 与 (声明类, field) 双 owner 查询。
     * @param unpredictedClasses  无法预测的类内部名（动态代理/hidden/lambda/字节不可读/
     *                           定义失败等），非空时调用方必须保守判决。
     */
    public record Prediction(boolean success, String reason, Map<String, long[]> offsetsByField,
                            Set<String> driftedFields, Map<String, String> driftedFieldOwners,
                            Set<String> unpredictedClasses) {
        public Prediction {
            offsetsByField = offsetsByField == null ? Map.of() : Map.copyOf(offsetsByField);
            driftedFields = driftedFields == null ? Set.of() : Set.copyOf(driftedFields);
            driftedFieldOwners = driftedFieldOwners == null ? Map.of() : Map.copyOf(driftedFieldOwners);
            unpredictedClasses = unpredictedClasses == null ? Set.of() : Set.copyOf(unpredictedClasses);
        }
    }

    /**
     * 预测变更类实例字段表变化导致的偏移漂移（含已加载子孙类多级漂移）。
     *
     * @param changedInternal 变更类内部名
     * @param newBytes        变更类最终新字节
     * @param loadedBytes     全部已加载非 JDK 类旧字节（内部名 → 字节）
     * @param loaded          全部已加载类（用于确定 parent 加载器 / 已加载子孙 / live 旧布局）
     */
    public static Prediction predict(String changedInternal, byte[] newBytes,
                                     Map<String, byte[]> loadedBytes, Class<?>[] loaded) {
        if (changedInternal == null || newBytes == null) {
            return new Prediction(false, "missing changed class or new bytes", Map.of(), Set.of(), Map.of(), Set.of());
        }
        if (UNSAFE == null || OBJECT_FIELD_OFFSET == null) {
            return new Prediction(false, "sun.misc.Unsafe unavailable", Map.of(), Set.of(), Map.of(), Set.of());
        }
        Map<String, byte[]> loadedMap = new HashMap<>();
        if (loadedBytes != null) {
            loadedMap.putAll(loadedBytes);
        }
        Set<String> unpredicted = new LinkedHashSet<>();

        // ---- 1) 预测目标族：变更类（live）+ 已加载子孙（live，跳过 hidden/proxy/lambda 与 JDK） ----
        Class<?> liveChanged = findLoadedClass(changedInternal, loaded);
        List<Class<?>> targets = new ArrayList<>();
        if (liveChanged != null) {
            targets.add(liveChanged);
            for (Class<?> cls : loaded) {
                if (cls == null || cls == liveChanged || cls.isPrimitive() || cls.isArray()) {
                    continue;
                }
                if (isJdkInternal(internalName(cls))) {
                    continue;
                }
                try {
                    if (!liveChanged.isAssignableFrom(cls)) {
                        continue;
                    }
                } catch (Throwable ignored) {
                    continue;
                }
                if (cls.isHidden() || Proxy.isProxyClass(cls) || isLambdaLike(cls)) {
                    // 动态代理/hidden/lambda：字节通常不可读，布局无法预测 → 记入 unpredicted
                    unpredicted.add(internalName(cls));
                    continue;
                }
                targets.add(cls);
            }
        }

        // ---- 2) 目标族整条非 JDK 祖先链旧字节（避免包级私有父类因运行时包不同抛 IllegalAccessError） ----
        Map<String, byte[]> ancestorBytes = new HashMap<>();
        for (Class<?> target : targets) {
            Class<?> c = target.getSuperclass();
            while (c != null && !isJdkInternal(internalName(c))) {
                String internal = internalName(c);
                if (!ancestorBytes.containsKey(internal)) {
                    byte[] bytes = loadedMap.get(internal);
                    if (bytes == null) {
                        bytes = readBytes(c);
                    }
                    if (bytes == null) {
                        unpredicted.add(internal);
                    } else {
                        ancestorBytes.put(internal, bytes);
                    }
                }
                c = c.getSuperclass();
            }
        }

        Map<String, byte[]> oldMap = new HashMap<>(loadedMap);
        oldMap.putAll(ancestorBytes);
        Map<String, byte[]> newMap = new HashMap<>(oldMap);
        newMap.put(changedInternal, newBytes);

        ClassLoader parent = parentLoader(loaded);
        Map<String, long[]> offsetsByField = new LinkedHashMap<>();
        Map<String, String> driftedFieldOwners = new LinkedHashMap<>();
        Set<String> driftedFields = new LinkedHashSet<>();
        try {
            EphemeralClassLoader oldLoader = new EphemeralClassLoader(parent, oldMap);
            EphemeralClassLoader newLoader = new EphemeralClassLoader(parent, newMap);

            // 变更类旧布局（live 缺失时回退旧字节加载；旧字节也缺失 → 无法预测）
            Class<?> oldChanged = liveChanged;
            if (oldChanged == null) {
                oldChanged = loadChecked(oldLoader, changedInternal, unpredicted);
            }
            // 变更类新布局
            Class<?> newChanged = loadChecked(newLoader, changedInternal, unpredicted);
            if (newChanged == null) {
                return new Prediction(true, null, offsetsByField, driftedFields, driftedFieldOwners, unpredicted);
            }
            if (oldChanged == null) {
                return new Prediction(false, "changed class old layout unavailable: " + changedInternal,
                        Map.of(), Set.of(), Map.of(), Set.of());
            }
            if (liveChanged == null) {
                // 变更类未加载：以临时加载的旧字节类作为遍历根（旧布局与 live 等价）
                targets.add(oldChanged);
            }

            // 目标类族（变更类 + 子孙）在新临时加载器中的对应类（旧字节，布局随新祖先变化）
            Map<String, Class<?>> newTargetClasses = new HashMap<>();
            newTargetClasses.put(changedInternal, newChanged);
            for (Class<?> target : targets) {
                String internal = internalName(target);
                if (internal.equals(changedInternal)) {
                    continue;
                }
                Class<?> c = loadChecked(newLoader, internal, unpredicted);
                if (c != null) {
                    newTargetClasses.put(internal, c);
                }
            }
            for (String internal : ancestorBytes.keySet()) {
                Class<?> c = loadChecked(newLoader, internal, unpredicted);
                if (c != null) {
                    newTargetClasses.put(internal, c);
                }
            }

            // ---- 3) 逐目标类遍历字段链（含继承），解析实际声明类，比较旧/新偏移 ----
            for (Class<?> target : targets) {
                Class<?> root = target != liveChanged ? target : oldChanged;
                Class<?> c = root;
                while (c != null) {
                    for (Field field : c.getDeclaredFields()) {
                        if (Modifier.isStatic(field.getModifiers())) {
                            continue;
                        }
                        String fieldName = field.getName();
                        String declaringInternal = internalName(c);
                        // 旧偏移：live 声明类（重定义前布局）
                        long oldOffset = offsetOf(c, fieldName);
                        // 新偏移：临时加载器中对应声明类（变更类声明 → 新字节；其余 → 旧字节）
                        Class<?> newDeclaring = newTargetClasses.get(declaringInternal);
                        long newOffset = newDeclaring == null ? -1L : offsetOf(newDeclaring, fieldName);
                        recordField(offsetsByField, driftedFields, driftedFieldOwners,
                                fieldName, declaringInternal, oldOffset, newOffset);
                    }
                    c = c.getSuperclass();
                }
                // 变更类自身：新布局新增的字段（旧布局不存在，旧偏移 -1，必然漂移）
                // —— 链遍历只覆盖 live 声明字段，新增字段必须显式遍历新类声明表
                if (internalName(target).equals(changedInternal)) {
                    for (Field newField : newChanged.getDeclaredFields()) {
                        if (Modifier.isStatic(newField.getModifiers())) {
                            continue;
                        }
                        String fieldName = newField.getName();
                        if (offsetsByField.containsKey(fieldName)) {
                            continue; // 链遍历已记录（声明于变更类，旧布局已存在）
                        }
                        recordField(offsetsByField, driftedFields, driftedFieldOwners,
                                fieldName, changedInternal, -1L, offsetOf(newChanged, fieldName));
                    }
                }
            }
            return new Prediction(true, null, offsetsByField, driftedFields, driftedFieldOwners, unpredicted);
        } catch (Throwable t) {
            return new Prediction(false, "prediction failed: " + t, Map.of(), Set.of(), Map.of(), Set.of());
        }
    }

    /** 记录字段偏移对；漂移时登记漂移字段与声明类（遮蔽字段合并多个声明类）。 */
    private static void recordField(Map<String, long[]> offsetsByField, Set<String> driftedFields,
                                    Map<String, String> driftedFieldOwners, String fieldName,
                                    String declaringInternal, long oldOffset, long newOffset) {
        offsetsByField.put(fieldName, new long[]{oldOffset, newOffset});
        if (oldOffset != newOffset) {
            driftedFields.add(fieldName);
            String existing = driftedFieldOwners.get(fieldName);
            if (existing == null) {
                driftedFieldOwners.put(fieldName, declaringInternal);
            } else if (!existing.equals(declaringInternal) && !existing.contains(declaringInternal)) {
                // 同名字段被不同声明类遮蔽：合并声明类（以 ";" 分隔，内部名不含该字符）
                driftedFieldOwners.put(fieldName, existing + ";" + declaringInternal);
            }
        }
    }

    /** 在未初始化的临时加载类上取字段偏移（不触发 {@code <clinit>}）。 */
    private static long offsetOf(Class<?> clazz, String fieldName) {
        try {
            Field field = clazz.getDeclaredField(fieldName);
            return ((Number) OBJECT_FIELD_OFFSET.invoke(UNSAFE, field)).longValue();
        } catch (NoSuchFieldException e) {
            return -1L;
        } catch (Throwable t) {
            return -1L;
        }
    }

    /**
     * 从临时加载器加载非 JDK 类并校验字节确由该加载器定义；
     * 缺失/损坏（defineClass 失败或回退 parent）时记入 unpredicted 并返回 null。
     */
    private static Class<?> loadChecked(EphemeralClassLoader loader, String internal, Set<String> unpredicted) {
        try {
            Class<?> clazz = loader.loadClass(binaryName(internal));
            if (clazz == null || clazz.getClassLoader() != loader) {
                unpredicted.add(internal);
                return null;
            }
            return clazz;
        } catch (Throwable t) {
            unpredicted.add(internal);
            return null;
        }
    }

    private static Class<?> findLoadedClass(String internal, Class<?>[] loaded) {
        if (loaded == null) {
            return null;
        }
        for (Class<?> cls : loaded) {
            if (cls != null && internalName(cls).equals(internal)) {
                return cls;
            }
        }
        return null;
    }

    /** lambda 类判定（类名含 {@code $$Lambda}）。 */
    private static boolean isLambdaLike(Class<?> cls) {
        return cls.getName().contains("$$Lambda");
    }

    private static boolean isJdkInternal(String internal) {
        return internal.startsWith("java/") || internal.startsWith("javax/") || internal.startsWith("jdk/")
                || internal.startsWith("sun/") || internal.startsWith("com/sun/");
    }

    private static String internalName(Class<?> cls) {
        return cls.getName().replace('.', '/');
    }

    private static String binaryName(String internal) {
        return internal.replace('/', '.');
    }

    private static byte[] readBytes(Class<?> cls) {
        ClassLoader loader = cls.getClassLoader();
        if (loader == null) {
            return null;
        }
        String name = cls.getName().replace('.', '/') + ".class";
        try (java.io.InputStream in = loader.getResourceAsStream(name)) {
            if (in == null) {
                return null;
            }
            return in.readAllBytes();
        } catch (Throwable t) {
            return null;
        }
    }

    private static ClassLoader parentLoader(Class<?>[] loaded) {
        if (loaded != null) {
            for (Class<?> cls : loaded) {
                if (cls != null && cls.getClassLoader() != null) {
                    return cls.getClassLoader();
                }
            }
        }
        return LayoutPredictor.class.getClassLoader();
    }
}
