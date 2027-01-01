package lab.watt.hotreload.core.redefine.offset;

import java.util.Map;

/**
 * 临时类加载器（WS-D / Phase 2，T302；P3 增强：加载目标类族整条非 JDK 祖先链）。
 *
 * <p>用于布局预测：仅加载预测所需的类，字节映射覆盖优先（变更类用新字节，已加载子孙类
 * 与整条非 JDK 祖先链用旧字节，避免包级私有父类因运行时包不同抛 IllegalAccessError），
 * JDK 平台类由 parent 加载。使用 {@code defineClass} 定义类，<b>不触发静态初始化</b>
 * （{@code <clinit>} 不执行）。</p>
 *
 * <p>预测失败（字节缺失/定义失败）由调用方捕获并返回 unpredicted。</p>
 */
final class EphemeralClassLoader extends ClassLoader {

    private final Map<String, byte[]> byteMap;

    EphemeralClassLoader(ClassLoader parent, Map<String, byte[]> byteMap) {
        super(parent);
        this.byteMap = byteMap;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) {
        synchronized (getClassLoadingLock(name)) {
            Class<?> clazz = findLoadedClass(name);
            if (clazz == null) {
                String internal = name.replace('.', '/');
                byte[] bytes = byteMap.get(internal);
                if (bytes != null) {
                    // defineClass 只链接不初始化，保证不执行用户 <clinit>
                    clazz = defineClass(name, bytes, 0, bytes.length);
                }
                if (clazz == null) {
                    try {
                        clazz = getParent().loadClass(name);
                    } catch (ClassNotFoundException e) {
                        throw new RuntimeException("ephemeral loader cannot load " + name, e);
                    }
                }
            }
            if (resolve) {
                resolveClass(clazz);
            }
            return clazz;
        }
    }
}
