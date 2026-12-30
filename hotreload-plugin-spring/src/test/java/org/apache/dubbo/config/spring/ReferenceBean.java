package org.apache.dubbo.config.spring;

/**
 * 测试桩：模拟 Dubbo {@code org.apache.dubbo.config.spring.ReferenceBean} 的最小可观察实现。
 */
public class ReferenceBean<T> {

    private String id;
    private Class<?> interfaceClass;
    private String interfaceName;
    private String version;
    private int timeout;
    private T ref;

    public ReferenceBean() {
    }

    public ReferenceBean(String id, Class<?> interfaceClass) {
        this.id = id;
        this.interfaceClass = interfaceClass;
        this.interfaceName = interfaceClass == null ? null : interfaceClass.getName();
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public Class<?> getInterface() {
        return interfaceClass;
    }

    public void setInterfaceClass(Class<?> interfaceClass) {
        this.interfaceClass = interfaceClass;
        this.interfaceName = interfaceClass == null ? null : interfaceClass.getName();
    }

    public String getInterfaceName() {
        return interfaceName;
    }

    public void setInterfaceName(String interfaceName) {
        this.interfaceName = interfaceName;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public int getTimeout() {
        return timeout;
    }

    public void setTimeout(int timeout) {
        this.timeout = timeout;
    }

    public T getRef() {
        return ref;
    }

    public void setRef(T ref) {
        this.ref = ref;
    }
}
