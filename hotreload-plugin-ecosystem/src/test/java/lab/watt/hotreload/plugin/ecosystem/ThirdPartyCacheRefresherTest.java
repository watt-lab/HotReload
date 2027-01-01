package lab.watt.hotreload.plugin.ecosystem;

import cn.hutool.core.bean.BeanDescCache;
import cn.hutool.core.bean.BeanInfoCache;
import cn.hutool.core.bean.BeanUtil;
import com.alibaba.excel.metadata.property.ExcelContentProperty;
import com.alibaba.excel.util.ClassUtils;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONFactory;
import com.alibaba.fastjson2.reader.ObjectReaderProvider;
import com.alibaba.fastjson2.writer.ObjectWriterProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.type.TypeFactory;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentMap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * US6：Jackson / Fastjson2 / Gson / HuTool / EasyExcel 缓存清理测试。
 *
 * <p>Gson/ObjectMapper 的构造钩子在单测环境没有 Instrumentation，因此通过
 * {@link InstanceTracker#registerGson(Object)}/{@link InstanceTracker#registerObjectMapper(Object)}
 * 注入跟踪实例后验证清理逻辑（与 ByteBuddy Advice 调用的注册入口一致）。</p>
 */
class ThirdPartyCacheRefresherTest {

    public static class Sample {
        public String name;
        public int count;

        public Sample() {
        }

        public Sample(String name, int count) {
            this.name = name;
            this.count = count;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public int getCount() {
            return count;
        }

        public void setCount(int count) {
            this.count = count;
        }
    }

    @Test
    void emptyOrUnrelatedClassInputIsSafe() {
        ThirdPartyCacheRefresher.refreshForClasses(List.of());
        ThirdPartyCacheRefresher.refreshForClasses(List.of(String.class));
    }

    @Test
    void clearsJacksonMapperAndTypeFactoryCaches() throws Exception {
        InstanceTracker.clear();
        ObjectMapper mapper = new ObjectMapper();
        InstanceTracker.registerObjectMapper(mapper);

        Sample sample = new Sample("jackson", 1);
        String json = mapper.writeValueAsString(sample);
        assertTrue(json.contains("jackson"));
        assertEquals("jackson", mapper.readValue(json, Sample.class).getName());

        Object typeFactory = readField(mapper, "_typeFactory");
        Object typeCache = readField(typeFactory, "_typeCache");
        assertTrue(cacheSize(typeCache) > 0, "ObjectMapper TypeFactory._typeCache should be populated");

        Map<?, ?> rootDeserializers = (Map<?, ?>) readField(mapper, "_rootDeserializers");
        assertFalse(rootDeserializers.isEmpty(), "ObjectMapper._rootDeserializers should be populated");

        Object serializerProvider = readField(mapper, "_serializerProvider");
        Object serializerCache = readField(serializerProvider, "_serializerCache");
        Object sharedMap = readField(serializerCache, "_sharedMap");
        assertTrue(cacheSize(sharedMap) > 0, "SerializerCache._sharedMap should be populated");

        Object deserializationContext = readField(mapper, "_deserializationContext");
        Object deserializerCache = readField(deserializationContext, "_cache");
        Object cachedDeserializers = readField(deserializerCache, "_cachedDeserializers");
        assertTrue(cacheSize(cachedDeserializers) > 0, "DeserializerCache._cachedDeserializers should be populated");

        ThirdPartyCacheRefresher.refreshForClasses(List.of(Sample.class));

        assertTrue(cacheSize(typeCache) == 0, "TypeFactory._typeCache should be cleared");
        assertTrue(rootDeserializers.isEmpty(), "ObjectMapper._rootDeserializers should be cleared");
        assertTrue(cacheSize(sharedMap) == 0, "SerializerCache._sharedMap should be cleared");
        assertTrue(cacheSize(cachedDeserializers) == 0, "DeserializerCache._cachedDeserializers should be cleared");
        assertTrue(cacheSize(readField(TypeFactory.defaultInstance(), "_typeCache")) == 0,
                "default TypeFactory._typeCache should be cleared");

        // 清理后仍可正常序列化/反序列化
        Sample roundTrip = mapper.readValue(mapper.writeValueAsString(sample), Sample.class);
        assertEquals("jackson", roundTrip.getName());
        assertEquals(1, roundTrip.getCount());
    }

    @Test
    void clearsFastjson2DefaultProviderCaches() throws Exception {
        Sample sample = new Sample("fastjson2", 2);
        String json = JSON.toJSONString(sample);
        assertTrue(json.contains("fastjson2"));
        assertEquals("fastjson2", JSON.parseObject(json, Sample.class).getName());

        ObjectReaderProvider readerProvider = JSONFactory.getDefaultObjectReaderProvider();
        ObjectWriterProvider writerProvider = JSONFactory.getDefaultObjectWriterProvider();
        ConcurrentMap<?, ?> readerCache = (ConcurrentMap<?, ?>) readField(readerProvider, "cache");
        ConcurrentMap<?, ?> writerCache = (ConcurrentMap<?, ?>) readField(writerProvider, "cache");
        assertFalse(readerCache.isEmpty(), "Fastjson2 reader provider cache should be populated");
        assertFalse(writerCache.isEmpty(), "Fastjson2 writer provider cache should be populated");

        ThirdPartyCacheRefresher.refreshForClasses(List.of(Sample.class));

        assertTrue(readerCache.isEmpty(), "Fastjson2 reader provider cache should be cleared");
        assertTrue(writerCache.isEmpty(), "Fastjson2 writer provider cache should be cleared");

        assertEquals("fastjson2", JSON.parseObject(JSON.toJSONString(sample), Sample.class).getName());
    }

    @Test
    void clearsGsonTypeTokenCacheForTrackedInstancesOnly() throws Exception {
        InstanceTracker.clear();
        Gson tracked = new Gson();
        Gson untracked = new Gson();
        String json = tracked.toJson(new Sample("gson", 3));
        assertTrue(json.contains("gson"));
        untracked.toJson(new Sample("untracked", 4));

        ConcurrentMap<?, ?> trackedCache = (ConcurrentMap<?, ?>) readField(tracked, "typeTokenCache");
        ConcurrentMap<?, ?> untrackedCache = (ConcurrentMap<?, ?>) readField(untracked, "typeTokenCache");
        assertFalse(trackedCache.isEmpty(), "Gson.typeTokenCache should be populated");
        assertFalse(untrackedCache.isEmpty(), "untracked Gson.typeTokenCache should be populated");

        InstanceTracker.registerGson(tracked);
        assertNotNull(tracked.fromJson(json, Sample.class));

        ThirdPartyCacheRefresher.refreshForClasses(List.of(Sample.class));

        assertTrue(trackedCache.isEmpty(), "tracked Gson.typeTokenCache should be cleared");
        assertFalse(untrackedCache.isEmpty(), "untracked Gson instance must not be cleared");
        assertEquals("gson", tracked.fromJson(json, Sample.class).getName());
    }

    @Test
    void clearsHutoolBeanCaches() throws Exception {
        Sample sample = new Sample("hutool", 5);
        assertNotNull(BeanUtil.getBeanDesc(Sample.class));
        assertNotNull(BeanUtil.getPropertyDescriptorMap(Sample.class, false));
        assertNotNull(BeanUtil.beanToMap(sample));

        Object beanDescCache = readStaticField(BeanDescCache.class, "INSTANCE");
        Object bdCache = readField(beanDescCache, "bdCache");
        Object beanInfoCache = readStaticField(BeanInfoCache.class, "INSTANCE");
        Object pdCache = readField(beanInfoCache, "pdCache");
        assertTrue(mapSize(bdCache) > 0, "BeanDescCache.bdCache should be populated");
        assertTrue(mapSize(pdCache) > 0, "BeanInfoCache.pdCache should be populated");

        ThirdPartyCacheRefresher.refreshForClasses(List.of(Sample.class));

        assertEquals(0, mapSize(bdCache), "BeanDescCache.bdCache should be cleared");
        assertEquals(0, mapSize(pdCache), "BeanInfoCache.pdCache should be cleared");

        Sample copy = BeanUtil.toBean(Map.of("name", "hutool2", "count", 6), Sample.class);
        assertEquals("hutool2", copy.getName());
        assertEquals(6, copy.getCount());
    }

    @Test
    void clearsEasyExcelClassUtilsCaches() throws Exception {
        Map<Object, Object> fieldCache = rawStaticMap(ClassUtils.class, "FIELD_CACHE");
        fieldCache.put(newFieldCacheKey(Sample.class), new Object());

        Map<Class<?>, Map<String, ExcelContentProperty>> classContentCache = ClassUtils.CLASS_CONTENT_CACHE;
        classContentCache.put(Sample.class, new HashMap<>());

        Map<ClassUtils.ContentPropertyKey, ExcelContentProperty> contentCache = ClassUtils.CONTENT_CACHE;
        contentCache.put(new ClassUtils.ContentPropertyKey(Sample.class, Sample.class, "name"),
                new ExcelContentProperty());

        Object fieldThreadLocal = readStaticField(ClassUtils.class, "FIELD_THREAD_LOCAL");
        assertTrue(fieldThreadLocal instanceof ThreadLocal<?>);
        @SuppressWarnings("unchecked")
        ThreadLocal<Object> threadLocal = (ThreadLocal<Object>) fieldThreadLocal;
        threadLocal.set(new HashMap<>());

        assertFalse(fieldCache.isEmpty());
        assertFalse(classContentCache.isEmpty());
        assertFalse(contentCache.isEmpty());

        ThirdPartyCacheRefresher.refreshForClasses(List.of(Sample.class));

        assertTrue(fieldCache.isEmpty(), "EasyExcel FIELD_CACHE should be cleared");
        assertTrue(classContentCache.isEmpty(), "EasyExcel CLASS_CONTENT_CACHE should be cleared");
        assertTrue(contentCache.isEmpty(), "EasyExcel CONTENT_CACHE should be cleared");
        assertNull(threadLocal.get(), "EasyExcel FIELD_THREAD_LOCAL should be removed");
    }

    @Test
    void clearsJackson3MapperAndTypeFactoryCaches() throws Exception {
        InstanceTracker.clear();
        Class<?> mapperClass = Class.forName("tools.jackson.databind.ObjectMapper");
        Object mapper = mapperClass.getDeclaredConstructor().newInstance();
        InstanceTracker.registerObjectMapper(mapper);

        Sample sample = new Sample("jackson3", 7);
        Object json = invokeWriteAsString(mapper, sample);
        assertTrue(json.toString().contains("jackson3"));
        // readValue 会填充 _rootDeserializers
        invokeReadValue(mapper, json.toString(), Sample.class);

        Object typeFactory = readField(mapper, "_typeFactory");
        Object typeCache = readField(typeFactory, "_typeCache");
        assertTrue(cacheSize(typeCache) > 0, "Jackson3 TypeFactory._typeCache should be populated");

        Map<?, ?> rootDeserializers = (Map<?, ?>) readField(mapper, "_rootDeserializers");
        assertFalse(rootDeserializers.isEmpty(), "Jackson3 ObjectMapper._rootDeserializers should be populated");

        ThirdPartyCacheRefresher.refreshForClasses(List.of(Sample.class));

        assertTrue(cacheSize(typeCache) == 0, "Jackson3 TypeFactory._typeCache should be cleared");
        assertTrue(rootDeserializers.isEmpty(), "Jackson3 ObjectMapper._rootDeserializers should be cleared");

        // 清理后仍可正常序列化/反序列化
        Object roundTrip = invokeReadValue(mapper, json.toString(), Sample.class);
        assertEquals("jackson3", readField(roundTrip, "name"));
        assertEquals(7, readField(roundTrip, "count"));
    }

    @Test
    void mapStructGuardIsSafeWhenPresent() throws Exception {
        // MapStruct 在 classpath 时，刷新不应破坏 Mappers 加载（无运行时静态缓存，安全跳过）
        Class<?> mappersClass = Class.forName("org.mapstruct.factory.Mappers");
        assertNotNull(mappersClass);
        assertDoesNotThrow(() -> ThirdPartyCacheRefresher.refreshForClasses(List.of(Sample.class)));
    }

    @Test
    void jackson3AndSpring7CoexistRegression() throws Exception {
        // Spring Boot 4 / Spring Framework 7 最小回归：Jackson 3（tools.jackson）与 Spring 7 上下文同在 classpath，
        // 插件刷新路径对两者都安全执行，不抛异常。
        Class<?> springContext = Class.forName("org.springframework.context.ConfigurableApplicationContext");
        assertNotNull(springContext);
        Class.forName("org.springframework.context.support.GenericApplicationContext");

        InstanceTracker.clear();
        Class<?> mapperClass = Class.forName("tools.jackson.databind.ObjectMapper");
        Object mapper = mapperClass.getDeclaredConstructor().newInstance();
        InstanceTracker.registerObjectMapper(mapper);

        Sample sample = new Sample("coexist", 9);
        Object json = invokeWriteAsString(mapper, sample);
        invokeReadValue(mapper, json.toString(), Sample.class);

        assertDoesNotThrow(() -> ThirdPartyCacheRefresher.refreshForClasses(List.of(Sample.class)));

        Object typeFactory = readField(mapper, "_typeFactory");
        assertTrue(cacheSize(readField(typeFactory, "_typeCache")) == 0,
                "Jackson3 TypeFactory._typeCache should be cleared in coexistence run");
        Sample roundTrip = (Sample) invokeReadValue(mapper, json.toString(), Sample.class);
        assertEquals("coexist", roundTrip.getName());
    }

    // ------------------------------------------------------------------
    // 反射辅助
    // ------------------------------------------------------------------

    private static Object readField(Object target, String name) throws Exception {
        Field field = findField(target.getClass(), name);
        assertNotNull(field, "field " + name + " not found on " + target.getClass().getName());
        field.setAccessible(true);
        return field.get(target);
    }

    private static Object readStaticField(Class<?> type, String name) throws Exception {
        Field field = findField(type, name);
        assertNotNull(field, "static field " + name + " not found on " + type.getName());
        field.setAccessible(true);
        return field.get(null);
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> rawStaticMap(Class<?> type, String name) throws Exception {
        return (Map<Object, Object>) readStaticField(type, name);
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // continue
            }
        }
        return null;
    }

    private static int cacheSize(Object cache) throws Exception {
        if (cache instanceof Map<?, ?> map) {
            return map.size();
        }
        Method size = cache.getClass().getMethod("size");
        size.setAccessible(true);
        return (Integer) size.invoke(cache);
    }

    private static int mapSize(Object map) throws Exception {
        if (map instanceof Map<?, ?> typed) {
            return typed.size();
        }
        Method size = map.getClass().getMethod("size");
        size.setAccessible(true);
        return (Integer) size.invoke(map);
    }

    private static Object newFieldCacheKey(Class<?> clazz) throws Exception {
        Class<?> keyClass = Class.forName("com.alibaba.excel.util.ClassUtils$FieldCacheKey");
        Class<?> holderClass = Class.forName("com.alibaba.excel.metadata.ConfigurationHolder");
        Constructor<?> constructor = keyClass.getDeclaredConstructor(Class.class, holderClass);
        constructor.setAccessible(true);
        return constructor.newInstance(clazz, null);
    }

    private static Object invokeWriteAsString(Object mapper, Object value) throws Exception {
        Method method = mapper.getClass().getMethod("writeValueAsString", Object.class);
        return method.invoke(mapper, value);
    }

    private static Object invokeReadValue(Object mapper, String json, Class<?> type) throws Exception {
        Method method = mapper.getClass().getMethod("readValue", String.class, Class.class);
        return method.invoke(mapper, json, type);
    }
}
