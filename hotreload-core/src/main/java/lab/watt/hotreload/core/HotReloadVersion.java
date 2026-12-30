package lab.watt.hotreload.core;

/**
 * 读取 jar manifest 中的 Implementation-Version；开发目录运行时退回 dev。
 */
public final class HotReloadVersion {

    private HotReloadVersion() {
    }

    public static String current() {
        Package pkg = HotReloadVersion.class.getPackage();
        String version = pkg == null ? null : pkg.getImplementationVersion();
        return version == null || version.isBlank() ? "dev" : version;
    }
}
