package org.apache.dubbo.config.spring;

/**
 * 测试桩：模拟 Dubbo {@code org.apache.dubbo.config.spring.ServiceBean} 的最小可观察实现。
 */
public class ServiceBean<T> {

    private String id;
    private Class<?> interfaceClass;
    private String interfaceName;
    private T ref;
    private int unexportCount;
    private boolean exported = true;
    private boolean failOnUnexport;

    public ServiceBean() {
    }

    public ServiceBean(String id, Class<?> interfaceClass, T ref) {
        this.id = id;
        this.interfaceClass = interfaceClass;
        this.interfaceName = interfaceClass == null ? null : interfaceClass.getName();
        this.ref = ref;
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

    public T getRef() {
        return ref;
    }

    public void setRef(T ref) {
        this.ref = ref;
    }

    public boolean isExported() {
        return exported;
    }

    public int getUnexportCount() {
        return unexportCount;
    }

    public void setFailOnUnexport(boolean failOnUnexport) {
        this.failOnUnexport = failOnUnexport;
    }

    public void unexport() {
        unexportCount++;
        if (failOnUnexport) {
            throw new IllegalStateException("stub unexport failure");
        }
        exported = false;
    }
}
