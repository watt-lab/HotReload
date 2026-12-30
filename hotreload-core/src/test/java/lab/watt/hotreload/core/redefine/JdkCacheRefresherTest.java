package lab.watt.hotreload.core.redefine;

import org.junit.jupiter.api.Test;

import java.beans.BeanInfo;
import java.beans.Introspector;
import java.beans.PropertyDescriptor;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;
import java.io.Serializable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link JdkCacheRefresher} 回归测试：验证 Introspector 缓存清理生效、
 * ObjectStreamClass / Proxy 缓存清理（有权限时清缓存、无权限时安全降级）、
 * 空/null/异常输入隔离与清理后 Serializable/代理仍可正常使用。
 *
 * <p>ObjectStreamClass 与 Proxy 缓存清理依赖 {@code --add-opens}：
 * {@code java.base/java.io}、{@code java.base/java.lang}、{@code java.base/java.lang.reflect}，
 * 可选 {@code java.base/jdk.internal.loader}。测试按当前运行 JVM 是否开放了对应模块动态分支断言，
 * 因此在有/无 {@code --add-opens} 两种环境下都应稳定通过。</p>
 */
class JdkCacheRefresherTest {

    // ------------------------------------------------------------------
    // Introspector 缓存清理
    // ------------------------------------------------------------------

    @Test
    void introspectorCacheIsFlushedForRedefinedClass() throws Exception {
        BeanInfo first = Introspector.getBeanInfo(BeanFixture.class);
        assertNotNull(first);
        assertSame(first, Introspector.getBeanInfo(BeanFixture.class),
                "未清理前应命中 ThreadGroupContext 的 BeanInfo 缓存");

        JdkCacheRefresher.refresh(List.of(BeanFixture.class));

        BeanInfo after = Introspector.getBeanInfo(BeanFixture.class);
        assertNotNull(after);
        assertNotSame(first, after, "flushFromCaches 后应重新构建 BeanInfo");
        List<String> properties = propertyNames(after);
        assertTrue(properties.contains("name"), "重新构建的 BeanInfo 应包含 name 属性");
        assertTrue(properties.contains("age"), "重新构建的 BeanInfo 应包含 age 属性");
        assertSame(after, Introspector.getBeanInfo(BeanFixture.class),
                "重新获取后再次命中缓存");
    }

    // ------------------------------------------------------------------
    // ObjectStreamClass 缓存清理 / 安全降级
    // ------------------------------------------------------------------

    @Test
    void objectStreamClassCacheIsClearedWhenAccessibleOrSafelyDegraded() throws Exception {
        ObjectStreamClass before = ObjectStreamClass.lookup(SerializableFixture.class);
        assertNotNull(before);
        assertSame(before, ObjectStreamClass.lookup(SerializableFixture.class),
                "未清理前应命中 ObjectStreamClass 描述符缓存");

        JdkCacheRefresher.refresh(List.of(SerializableFixture.class));

        ObjectStreamClass after = ObjectStreamClass.lookup(SerializableFixture.class);
        assertNotNull(after);
        if (serialCacheAccessible()) {
            assertNotSame(before, after, "有权访问时应清理 ObjectStreamClass 描述符缓存");
        } else {
            assertSame(before, after, "无权访问时应安全降级，缓存保持原样且不抛异常");
        }
        assertEquals(fieldNames(before), fieldNames(after), "描述符字段应与清理前一致");
    }

    // ------------------------------------------------------------------
    // Proxy 代理类缓存清理 / 安全降级
    // ------------------------------------------------------------------

    @Test
    @SuppressWarnings("deprecation") // Proxy.getProxyClass 在 JDK 17 起标记为过时，但仍是验证代理类再生的直接 API
    void proxyClassCacheIsClearedWhenAccessibleOrSafelyDegraded() {
        ClassLoader loader = JdkCacheRefresherTest.class.getClassLoader();
        assertNotNull(loader);

        Class<?> first = Proxy.getProxyClass(loader, ProxyService.class);
        assertTrue(Proxy.isProxyClass(first));
        assertSame(first, Proxy.getProxyClass(loader, ProxyService.class),
                "未清理前应命中 Proxy 代理类缓存");

        JdkCacheRefresher.refresh(List.of(ProxyService.class));

        Class<?> after = Proxy.getProxyClass(loader, ProxyService.class);
        assertNotNull(after);
        assertTrue(Proxy.isProxyClass(after));
        if (proxyCacheAccessible()) {
            assertNotSame(first, after, "有权访问时应清理代理类缓存，Proxy.getProxyClass 重新生成代理类");
        } else {
            assertSame(first, after, "无权访问时应安全降级，代理类缓存保持原样");
        }

        // 清理后代理仍可正常创建与调用
        ProxyService service = (ProxyService) Proxy.newProxyInstance(loader,
                new Class<?>[]{ProxyService.class}, (proxy, method, args) -> "hello");
        assertEquals("hello", service.hello());
        assertTrue(Proxy.isProxyClass(service.getClass()));
    }

    // ------------------------------------------------------------------
    // 空 / null / 异常输入隔离
    // ------------------------------------------------------------------

    @Test
    void nullEmptyAndMalformedInputsAreIsolated() throws Exception {
        assertDoesNotThrow(() -> JdkCacheRefresher.refresh(null));
        assertDoesNotThrow(() -> JdkCacheRefresher.refresh(Collections.emptyList()));
        assertDoesNotThrow(() -> JdkCacheRefresher.refresh(List.of()));
        assertDoesNotThrow(() -> JdkCacheRefresher.refresh(Arrays.asList(null, null)));
        assertDoesNotThrow(() -> JdkCacheRefresher.refresh(
                Arrays.asList(int.class, String[].class, void.class)));

        // null 条目 / 基础类型 / bootstrap 类不应影响同批有效类的缓存清理
        BeanInfo before = Introspector.getBeanInfo(BeanFixture.class);
        List<Class<?>> mixed = new ArrayList<>();
        mixed.add(null);
        mixed.add(BeanFixture.class);
        mixed.add(int.class);
        mixed.add(String[].class);
        mixed.add(String.class);
        mixed.add(null);
        JdkCacheRefresher.refresh(mixed);
        BeanInfo after = Introspector.getBeanInfo(BeanFixture.class);
        assertNotSame(before, after, "单类异常输入不应影响同批有效类的缓存清理");

        // 入参集合自身抛异常时不得向调用方传播
        Collection<Class<?>> brokenIterator = new AbstractCollection<>() {
            @Override
            public Iterator<Class<?>> iterator() {
                throw new IllegalStateException("iterator boom");
            }

            @Override
            public int size() {
                return 1;
            }
        };
        assertDoesNotThrow(() -> JdkCacheRefresher.refresh(brokenIterator));

        Collection<Class<?>> brokenIsEmpty = new AbstractCollection<>() {
            @Override
            public Iterator<Class<?>> iterator() {
                return Collections.emptyIterator();
            }

            @Override
            public int size() {
                return 0;
            }

            @Override
            public boolean isEmpty() {
                throw new IllegalStateException("isEmpty boom");
            }
        };
        assertDoesNotThrow(() -> JdkCacheRefresher.refresh(brokenIsEmpty));
    }

    // ------------------------------------------------------------------
    // 重复调用幂等 + 清理后 Serializable/代理仍可用
    // ------------------------------------------------------------------

    @Test
    void repeatedRefreshIsIdempotentAndCachesRemainUsable() throws Exception {
        List<Class<?>> classes = List.of(BeanFixture.class, SerializableFixture.class,
                ProxyService.class);

        BeanInfo first = Introspector.getBeanInfo(BeanFixture.class);
        JdkCacheRefresher.refresh(classes);
        BeanInfo second = Introspector.getBeanInfo(BeanFixture.class);
        assertNotSame(first, second);

        // 重复调用：幂等且不抛异常，再次清理仍生效
        assertDoesNotThrow(() -> JdkCacheRefresher.refresh(classes));
        BeanInfo third = Introspector.getBeanInfo(BeanFixture.class);
        assertNotSame(second, third);

        // 清理后 Serializable 类序列化/反序列化正常
        SerializableFixture source = new SerializableFixture("alpha", 42);
        SerializableFixture copy = deserialize(serialize(source), SerializableFixture.class);
        assertEquals(source, copy);
        assertEquals("alpha", copy.getName());
        assertEquals(42, copy.getValue());

        // 清理后代理类可正常创建与调用
        ClassLoader loader = JdkCacheRefresherTest.class.getClassLoader();
        Object proxy = Proxy.newProxyInstance(loader, new Class<?>[]{ProxyService.class},
                (p, method, args) -> "hello");
        assertEquals("hello", ((ProxyService) proxy).hello());
        assertTrue(Proxy.isProxyClass(proxy.getClass()));
    }

    // ------------------------------------------------------------------
    // 环境探测（与 JdkCacheRefresher 的访问路径保持一致）
    // ------------------------------------------------------------------

    private static boolean serialCacheAccessible() {
        try {
            Class<?> caches = Class.forName("java.io.ObjectStreamClass$Caches", false, null);
            Field cacheField = caches.getDeclaredField("localDescs");
            cacheField.setAccessible(true);
            Object classCache = cacheField.get(null);
            Field mapField = findField(classCache.getClass(), "map");
            if (mapField == null) {
                return false;
            }
            mapField.setAccessible(true);
            return mapField.get(classCache) instanceof ClassValue<?>;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean proxyCacheAccessible() {
        String fieldName = null;
        Field cacheField = null;
        for (String candidate : new String[]{"proxyClassCache", "proxyCache"}) {
            try {
                Field field = Proxy.class.getDeclaredField(candidate);
                if (!Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                fieldName = candidate;
                try {
                    field.setAccessible(true);
                    cacheField = field;
                } catch (Throwable ignored) {
                    // 字段存在但模块未开放：继续看 ClassLoader map 路径是否可用
                }
                break;
            } catch (NoSuchFieldException ignored) {
                // 尝试下一个候选字段名
            } catch (Throwable t) {
                return false;
            }
        }
        if (fieldName == null) {
            return false;
        }

        if ("proxyCache".equals(fieldName)) {
            // JDK 17+：removeAll 路径（字段 + jdk.internal.loader 均开放）
            if (cacheField != null) {
                try {
                    Method removeAll = cacheField.getType().getMethod("removeAll", ClassLoader.class);
                    removeAll.setAccessible(true);
                    return true;
                } catch (Throwable ignored) {
                    // 继续探测 ClassLoaderValue map 路径
                }
            }
            // ClassLoaderValue map 路径（java.base/java.lang 开放）
            return classLoaderValueMapAccessible();
        }

        // 旧版 WeakCache 路径（proxyClassCache）
        if (cacheField == null) {
            return false;
        }
        Object cache;
        try {
            cache = cacheField.get(null);
        } catch (Throwable t) {
            return false;
        }
        if (cache == null) {
            return false;
        }
        if (cache.getClass().getName().startsWith("jdk.internal.loader.")) {
            return classLoaderValueMapAccessible();
        }
        try {
            Method removeAll = cache.getClass().getMethod("removeAll", ClassLoader.class);
            removeAll.setAccessible(true);
            return true;
        } catch (Throwable ignored) {
            // 继续探测
        }
        try {
            Method removeAll = cache.getClass().getMethod("removeAll");
            removeAll.setAccessible(true);
            return true;
        } catch (Throwable ignored) {
            // 继续探测
        }
        try {
            Field mapField = findField(cache.getClass(), "map");
            if (mapField == null) {
                return false;
            }
            mapField.setAccessible(true);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean classLoaderValueMapAccessible() {
        try {
            Method method = ClassLoader.class.getDeclaredMethod("createOrGetClassLoaderValueMap");
            method.setAccessible(true);
            return true;
        } catch (NoSuchMethodException ignored) {
            // 尝试字段后备路径
        } catch (Throwable t) {
            return false;
        }
        try {
            Field field = ClassLoader.class.getDeclaredField("classLoaderValueMap");
            field.setAccessible(true);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static Field findField(Class<?> start, String name) {
        for (Class<?> type = start; type != null && type != Object.class; type = type.getSuperclass()) {
            try {
                return type.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // 继续向父类查找
            }
        }
        return null;
    }

    private static List<String> propertyNames(BeanInfo beanInfo) {
        List<String> names = new ArrayList<>();
        for (PropertyDescriptor descriptor : beanInfo.getPropertyDescriptors()) {
            names.add(descriptor.getName());
        }
        return names;
    }

    private static List<String> fieldNames(ObjectStreamClass descriptor) {
        List<String> names = new ArrayList<>();
        for (java.io.ObjectStreamField field : descriptor.getFields()) {
            names.add(field.getName());
        }
        return names;
    }

    private static byte[] serialize(Object value) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(buffer)) {
            out.writeObject(value);
        }
        return buffer.toByteArray();
    }

    private static <T> T deserialize(byte[] bytes, Class<T> type) throws Exception {
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
            return type.cast(in.readObject());
        }
    }

    // ------------------------------------------------------------------
    // 测试夹具
    // ------------------------------------------------------------------

    public static class BeanFixture {
        private String name;
        private int age;

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public int getAge() {
            return age;
        }

        public void setAge(int age) {
            this.age = age;
        }
    }

    public static class SerializableFixture implements Serializable {
        private static final long serialVersionUID = 1L;

        private String name;
        private int value;

        public SerializableFixture() {
        }

        public SerializableFixture(String name, int value) {
            this.name = name;
            this.value = value;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public int getValue() {
            return value;
        }

        public void setValue(int value) {
            this.value = value;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof SerializableFixture that)) {
                return false;
            }
            return value == that.value && Objects.equals(name, that.name);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, value);
        }
    }

    public interface ProxyService {
        String hello();
    }
}
