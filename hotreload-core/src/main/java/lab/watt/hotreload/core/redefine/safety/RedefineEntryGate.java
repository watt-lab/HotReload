package lab.watt.hotreload.core.redefine.safety;

import org.objectweb.asm.ClassReader;

/**
 * 重定义入口字节校验（FR-SAFE-01 / US4 入口校验）。
 *
 * <p>校验 class 文件 magic / 版本 / 常量池可解析 / 内部名合法；校验失败返回 false，
 * 由安全门以 {@link SafetyCode#REDEFINE_BYTES_INVALID} 拒绝。</p>
 */
public final class RedefineEntryGate {

    private static final int MAGIC = 0xCAFEBABE;
    private static final int MIN_MAJOR = 45; // JDK 1.1
    private static final int MAX_MAJOR = 70; // 覆盖到较新 class 文件版本

    private RedefineEntryGate() {
    }

    /**
     * 校验字节是否为合法 class 文件。
     */
    public static boolean isValid(byte[] bytes) {
        if (bytes == null || bytes.length < 10) {
            return false;
        }
        // magic（考虑大端）
        int magic = ((bytes[0] & 0xFF) << 24) | ((bytes[1] & 0xFF) << 16)
                | ((bytes[2] & 0xFF) << 8) | (bytes[3] & 0xFF);
        if (magic != MAGIC) {
            return false;
        }
        int minor = ((bytes[4] & 0xFF) << 8) | (bytes[5] & 0xFF);
        int major = ((bytes[6] & 0xFF) << 8) | (bytes[7] & 0xFF);
        if (major < MIN_MAJOR || major > MAX_MAJOR) {
            return false;
        }
        // 常量池可解析 / 结构合法：ASM 能完整解析即视为合法
        try {
            ClassReader reader = new ClassReader(bytes);
            reader.getClassName();
        } catch (Throwable t) {
            return false;
        }
        return true;
    }
}
