package lab.watt.hotreload.plugin.spring;

import jakarta.persistence.Cache;
import jakarta.persistence.Converter;
import jakarta.persistence.Embeddable;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityGraph;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.Query;
import jakarta.persistence.SynchronizationType;
import jakarta.persistence.PersistenceUnitUtil;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.metamodel.Metamodel;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.cache.spi.CacheImplementor;
import org.hibernate.cfg.Configuration;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.query.spi.QueryInterpretationCache;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.context.support.GenericApplicationContext;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SpringHibernateRefresher} 回归测试：基于本地离线仓库真实 hibernate-core 6.2.28.Final + H2 2.2.220
 * （无外部数据库，仅在内存库上构建 SessionFactory 验证真实缓存清理路径），并用动态代理桩覆盖
 * 二级缓存 evict 调用、Spring 包装 Bean 解包、异常隔离、非实体类 no-op 与 Hibernate 缺失跳过等场景。
 *
 * <p>能力边界回归：本刷新器只清理缓存（{@code CacheImplementor.evictAllRegions()} +
 * {@code QueryInterpretationCache} 的 HQL/查询计划/原生查询参数缓存），不重建 SessionFactory；
 * 实体结构/映射变更仍需重启（见 {@link SpringHibernateRefresher} 类注释）。</p>
 */
class SpringHibernateRefresherTest {

    @Entity(name = "HotReloadHibernateTestEntity")
    public static class TestEntity {
        @Id
        public Long id;
        public String name;
    }

    @Entity(name = "HotReloadHibernateTransientEntity")
    public static class TransientFieldEntity {
        @Id
        public Long id;
        @jakarta.persistence.Transient
        public String transientField;
        public transient int javaTransientField;

        @Deprecated
        public String nonMappingHelper() {
            return "x";
        }
    }

    @Test
    void mappingFingerprintTracksPersistentFieldsAndSkipsTransientFields() {
        String fingerprint = SpringHibernateRefresher.mappingFingerprint(TestEntity.class);
        assertTrue(fingerprint.contains("F|id:java.lang.Long"), fingerprint);
        assertTrue(fingerprint.contains("F|name:java.lang.String"), fingerprint);
        assertTrue(fingerprint.contains("jakarta.persistence.Entity"), fingerprint);
        assertEquals(fingerprint, SpringHibernateRefresher.mappingFingerprint(TestEntity.class));

        String transientFingerprint = SpringHibernateRefresher.mappingFingerprint(TransientFieldEntity.class);
        assertTrue(transientFingerprint.contains("F|id:java.lang.Long"), transientFingerprint);
        assertFalse(transientFingerprint.contains("transientField"), transientFingerprint);
        assertFalse(transientFingerprint.contains("javaTransientField"), transientFingerprint);
        assertFalse(transientFingerprint.contains("Deprecated"), transientFingerprint);
        assertFalse(transientFingerprint.contains("nonMappingHelper"), transientFingerprint);
    }

    @MappedSuperclass
    public abstract static class TestMappedSuperclass {
    }

    public static class ChildOfMappedSuperclass extends TestMappedSuperclass {
    }

    @Embeddable
    public static class TestEmbeddable {
    }

    @Converter
    public static class TestConverter {
    }

    public static class PlainClass {
    }

    // ------------------------------------------------------------------
    // 真实 Hibernate SessionFactory + H2
    // ------------------------------------------------------------------

    @Test
    void entityMappingChangeRequestsFastRestart() {
        String dbName = "hotreload_hibernate_drift_" + System.nanoTime();
        try (SessionFactory sessionFactory = newSessionFactory(dbName, TestEntity.class);
             GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("entityManagerFactory", EntityManagerFactory.class, () -> sessionFactory);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            try {
                java.lang.reflect.Field field = SpringHibernateRefresher.class
                        .getDeclaredField("MAPPING_FINGERPRINTS");
                field.setAccessible(true);
                @SuppressWarnings("unchecked")
                Map<Class<?>, String> fingerprints = (Map<Class<?>, String>) field.get(null);
                fingerprints.put(TestEntity.class, "stale-baseline");
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
            lab.watt.hotreload.api.RestartRequestBus.clear();
            SpringHibernateRefresher.refreshForClasses(List.of(TestEntity.class));
            List<String> requests = lab.watt.hotreload.api.RestartRequestBus.drain();
            assertTrue(requests.stream().anyMatch(r -> r.contains("Hibernate/JPA entity structure")),
                    "entity mapping drift should request Fast Restart: " + requests);
        }
    }

    @Test
    void clearsRealHibernateQueryCachesForEntityClass() {
        String dbName = "hotreload_hibernate_real_" + System.nanoTime();
        try (SessionFactory sessionFactory = newSessionFactory(dbName, TestEntity.class);
             GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("entityManagerFactory", EntityManagerFactory.class, () -> sessionFactory);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            populateQueryCaches(sessionFactory);
            QueryInterpretationCache cache = queryCache(sessionFactory);
            assertTrue(cache.getNumberOfCachedHqlInterpretations() > 0,
                    "HQL interpretation cache should be populated by createQuery");
            assertTrue(cache.getNumberOfCachedQueryPlans() > 0,
                    "query plan cache should be populated by query execution");

            SpringHibernateRefresher.refreshForClasses(List.of(TestEntity.class));

            assertEquals(0, cache.getNumberOfCachedHqlInterpretations());
            assertEquals(0, cache.getNumberOfCachedQueryPlans());
            assertTrue(context.isActive());
            assertFalse(sessionFactory.isClosed());

            // 缓存清理后应用仍可正常执行查询，并自动重新填充缓存
            try (Session session = sessionFactory.openSession()) {
                List<TestEntity> rows = session
                        .createQuery("from HotReloadHibernateTestEntity", TestEntity.class)
                        .list();
                assertEquals(1, rows.size());
            }
            assertTrue(cache.getNumberOfCachedQueryPlans() > 0);

            // 非实体类重定义不应触碰 Hibernate 缓存
            int plansBefore = cache.getNumberOfCachedQueryPlans();
            int hqlBefore = cache.getNumberOfCachedHqlInterpretations();
            SpringHibernateRefresher.refreshForClasses(List.of(PlainClass.class, String.class));
            assertEquals(plansBefore, cache.getNumberOfCachedQueryPlans());
            assertEquals(hqlBefore, cache.getNumberOfCachedHqlInterpretations());
        }
    }

    private static SessionFactory newSessionFactory(String dbName, Class<?>... entityClasses) {
        Configuration configuration = new Configuration();
        configuration.setProperty("hibernate.connection.driver_class", "org.h2.Driver");
        configuration.setProperty("hibernate.connection.url",
                "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
        configuration.setProperty("hibernate.connection.username", "sa");
        configuration.setProperty("hibernate.connection.password", "");
        configuration.setProperty("hibernate.hbm2ddl.auto", "create");
        configuration.setProperty("hibernate.show_sql", "false");
        for (Class<?> entityClass : entityClasses) {
            configuration.addAnnotatedClass(entityClass);
        }
        return configuration.buildSessionFactory();
    }

    private static QueryInterpretationCache queryCache(SessionFactory sessionFactory) {
        return ((SessionFactoryImplementor) sessionFactory).getQueryEngine().getInterpretationCache();
    }

    private static void populateQueryCaches(SessionFactory sessionFactory) {
        try (Session session = sessionFactory.openSession()) {
            session.beginTransaction();
            TestEntity entity = new TestEntity();
            entity.id = 1L;
            entity.name = "alpha";
            session.persist(entity);
            session.createQuery("from HotReloadHibernateTestEntity", TestEntity.class).list();
            session.createQuery("select e.name from HotReloadHibernateTestEntity e", String.class).list();
            session.getTransaction().commit();
        }
    }

    // ------------------------------------------------------------------
    // 动态代理桩：二级缓存 evict 调用与 JPA 注解识别
    // ------------------------------------------------------------------

    @Test
    void evictsSecondLevelCacheForAllJpaEntityRelatedAnnotations() {
        AtomicInteger evictAllRegionsCalls = new AtomicInteger();
        SessionFactoryImplementor stub = stubSessionFactory(stubCache(evictAllRegionsCalls), null);
        try (GenericApplicationContext context = contextWithSessionFactory(stub)) {
            for (Class<?> jpaClass : List.of(
                    TestEntity.class,
                    TestMappedSuperclass.class,
                    ChildOfMappedSuperclass.class,
                    TestEmbeddable.class,
                    TestConverter.class)) {
                int before = evictAllRegionsCalls.get();
                SpringHibernateRefresher.refreshForClasses(List.of(jpaClass));
                assertEquals(before + 1, evictAllRegionsCalls.get(),
                        "evictAllRegions should be invoked for " + jpaClass.getName());
            }
            assertTrue(context.isActive());

            // 普通类、null、空集合、只含 null 的集合均为 no-op
            int callsBefore = evictAllRegionsCalls.get();
            assertDoesNotThrow(() -> SpringHibernateRefresher.refreshForClasses(null));
            assertDoesNotThrow(() -> SpringHibernateRefresher.refreshForClasses(List.of()));
            assertDoesNotThrow(() -> SpringHibernateRefresher.refreshForClasses(List.of(PlainClass.class, String.class)));
            assertDoesNotThrow(() -> SpringHibernateRefresher.refreshForClasses(
                    java.util.Arrays.asList(null, null)));
            assertEquals(callsBefore, evictAllRegionsCalls.get());
            assertTrue(context.isActive());
        }
    }

    private static GenericApplicationContext contextWithSessionFactory(SessionFactory sessionFactory) {
        GenericApplicationContext context = new GenericApplicationContext();
        context.registerBean("sessionFactory", SessionFactory.class, () -> sessionFactory);
        context.refresh();
        SpringContextRegistry.registerContext(context);
        return context;
    }

    // ------------------------------------------------------------------
    // Spring 包装 Bean 解包：EntityManagerFactoryInfo 风格与 FactoryBean 风格
    // ------------------------------------------------------------------

    @Test
    void resolvesSessionFactoryFromEntityManagerFactoryWrapperAndFactoryBean() {
        String dbName = "hotreload_hibernate_wrap_" + System.nanoTime();
        // 1. EntityManagerFactory 包装 Bean（模拟 Spring EntityManagerFactoryInfo 代理）：
        //    通过公开 getNativeEntityManagerFactory() 反射解包
        try (SessionFactory sessionFactory = newSessionFactory(dbName + "_native", TestEntity.class);
             GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("entityManagerFactory", EntityManagerFactory.class,
                    () -> new NativeEmfWrapper(sessionFactory));
            context.refresh();
            SpringContextRegistry.registerContext(context);

            populateQueryCaches(sessionFactory);
            assertTrue(queryCache(sessionFactory).getNumberOfCachedQueryPlans() > 0);
            SpringHibernateRefresher.refreshForClasses(List.of(TestEntity.class));
            assertEquals(0, queryCache(sessionFactory).getNumberOfCachedQueryPlans());
            assertEquals(0, queryCache(sessionFactory).getNumberOfCachedHqlInterpretations());
        }

        // 2. 仅实现 EntityManagerFactory#unwrap(SessionFactory) 的包装 Bean（无 getNativeEntityManagerFactory）
        try (SessionFactory sessionFactory = newSessionFactory(dbName + "_unwrap", TestEntity.class);
             GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("entityManagerFactory", EntityManagerFactory.class,
                    () -> new EmfWrapper(sessionFactory));
            context.refresh();
            SpringContextRegistry.registerContext(context);

            populateQueryCaches(sessionFactory);
            assertTrue(queryCache(sessionFactory).getNumberOfCachedQueryPlans() > 0);
            SpringHibernateRefresher.refreshForClasses(List.of(TestEntity.class));
            assertEquals(0, queryCache(sessionFactory).getNumberOfCachedQueryPlans());
        }

        // 3. FactoryBean<SessionFactory>（模拟 LocalSessionFactoryBean 风格，仅 &bean 存在）
        try (SessionFactory sessionFactory = newSessionFactory(dbName + "_factorybean", TestEntity.class);
             GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("sessionFactoryFactoryBean", SessionFactoryFactoryBean.class,
                    () -> new SessionFactoryFactoryBean(sessionFactory));
            context.refresh();
            SpringContextRegistry.registerContext(context);

            populateQueryCaches(sessionFactory);
            assertTrue(queryCache(sessionFactory).getNumberOfCachedQueryPlans() > 0);
            SpringHibernateRefresher.refreshForClasses(List.of(TestEntity.class));
            assertEquals(0, queryCache(sessionFactory).getNumberOfCachedQueryPlans());
            assertEquals(0, queryCache(sessionFactory).getNumberOfCachedHqlInterpretations());
        }
    }

    // ------------------------------------------------------------------
    // 异常隔离与缺少 Hibernate / 无上下文
    // ------------------------------------------------------------------

    @Test
    void isolatesFailuresAndKeepsOtherFactoriesWorking() {
        AtomicInteger evictCalls = new AtomicInteger();
        SessionFactoryImplementor failing = stubSessionFactory(stubCache(evictCalls),
                new IllegalStateException("getCache boom"));
        SessionFactoryImplementor healthy = stubSessionFactory(stubCache(evictCalls), null);
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("failingSessionFactory", SessionFactory.class, () -> failing);
            context.registerBean("healthySessionFactory", SessionFactory.class, () -> healthy);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            assertDoesNotThrow(() -> SpringHibernateRefresher.refreshForClasses(List.of(TestEntity.class)));
            assertEquals(1, evictCalls.get());
            assertTrue(context.isActive());
        }

        // 解包方法抛异常、unwrap 也抛异常的 EMF 包装 Bean：安全跳过
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("entityManagerFactory", EntityManagerFactory.class,
                    () -> new FailingEmfWrapper(stubEmfDelegate()));
            context.refresh();
            SpringContextRegistry.registerContext(context);
            assertDoesNotThrow(() -> SpringHibernateRefresher.refreshForClasses(List.of(TestEntity.class)));
            assertTrue(context.isActive());
        }
    }

    @Test
    void skipsSafelyWhenHibernateClassesAreNotLoadable() {
        AtomicInteger evictCalls = new AtomicInteger();
        SessionFactoryImplementor stub = stubSessionFactory(stubCache(evictCalls), null);
        try (GenericApplicationContext context = contextWithSessionFactory(stub)) {
            ClassLoader original = context.getClassLoader();
            context.setClassLoader(new ClassLoader(SpringHibernateRefresherTest.class.getClassLoader()) {
                @Override
                protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if (name.startsWith("org.hibernate.")) {
                        throw new ClassNotFoundException(name);
                    }
                    return super.loadClass(name, resolve);
                }
            });
            try {
                assertDoesNotThrow(() -> SpringHibernateRefresher.refreshForClasses(List.of(TestEntity.class)));
                assertEquals(0, evictCalls.get());
                assertTrue(context.isActive());
            } finally {
                context.setClassLoader(original);
            }
        }
    }

    @Test
    void emptyOrNoContextInputIsSafe() {
        assertDoesNotThrow(() -> SpringHibernateRefresher.refreshForClasses(null));
        assertDoesNotThrow(() -> SpringHibernateRefresher.refreshForClasses(List.of()));
        assertDoesNotThrow(() -> SpringHibernateRefresher.refreshForClasses(
                java.util.Arrays.asList(null, null)));
        assertDoesNotThrow(() -> SpringHibernateRefresher.refreshForClasses(List.of(TestEntity.class)));
    }

    // ------------------------------------------------------------------
    // 测试桩
    // ------------------------------------------------------------------

    private static CacheImplementor stubCache(AtomicInteger evictAllRegionsCalls) {
        return (CacheImplementor) Proxy.newProxyInstance(
                CacheImplementor.class.getClassLoader(),
                new Class<?>[]{CacheImplementor.class},
                (proxy, method, args) -> {
                    if ("evictAllRegions".equals(method.getName())) {
                        evictAllRegionsCalls.incrementAndGet();
                        return null;
                    }
                    if ("evictAll".equals(method.getName())) {
                        evictAllRegionsCalls.incrementAndGet();
                        return null;
                    }
                    if ("toString".equals(method.getName())) {
                        return "StubCacheImplementor";
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static SessionFactoryImplementor stubSessionFactory(Object cache, RuntimeException cacheFailure) {
        return (SessionFactoryImplementor) Proxy.newProxyInstance(
                SessionFactoryImplementor.class.getClassLoader(),
                new Class<?>[]{SessionFactoryImplementor.class},
                (proxy, method, args) -> {
                    if ("getCache".equals(method.getName())) {
                        if (cacheFailure != null) {
                            throw cacheFailure;
                        }
                        return cache;
                    }
                    if ("isClosed".equals(method.getName())) {
                        return false;
                    }
                    if ("getQueryEngine".equals(method.getName())) {
                        return null;
                    }
                    if ("toString".equals(method.getName())) {
                        return "StubSessionFactory";
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static EntityManagerFactory stubEmfDelegate() {
        return (EntityManagerFactory) Proxy.newProxyInstance(
                EntityManagerFactory.class.getClassLoader(),
                new Class<?>[]{EntityManagerFactory.class},
                (proxy, method, args) -> {
                    if ("toString".equals(method.getName())) {
                        return "StubEntityManagerFactory";
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return (char) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        return null;
    }

    /**
     * 最小 EntityManagerFactory 包装（委托给真实 SessionFactory），用于覆盖 JPA {@code unwrap(SessionFactory)} 路径；
     * 子类可追加 Spring {@code EntityManagerFactoryInfo} 风格的 {@code getNativeEntityManagerFactory()}。
     */
    public static class EmfWrapper implements EntityManagerFactory {
        protected final EntityManagerFactory delegate;

        public EmfWrapper(EntityManagerFactory delegate) {
            this.delegate = delegate;
        }

        @Override
        @SuppressWarnings("rawtypes")
        public EntityManager createEntityManager(Map map) {
            return delegate.createEntityManager(map);
        }

        @Override
        public EntityManager createEntityManager(SynchronizationType synchronizationType) {
            return delegate.createEntityManager(synchronizationType);
        }

        @Override
        @SuppressWarnings("rawtypes")
        public EntityManager createEntityManager(SynchronizationType synchronizationType, Map map) {
            return delegate.createEntityManager(synchronizationType, map);
        }

        @Override
        public EntityManager createEntityManager() {
            return delegate.createEntityManager();
        }

        @Override
        public CriteriaBuilder getCriteriaBuilder() {
            return delegate.getCriteriaBuilder();
        }

        @Override
        public Metamodel getMetamodel() {
            return delegate.getMetamodel();
        }

        @Override
        public boolean isOpen() {
            return delegate.isOpen();
        }

        @Override
        public void close() {
            delegate.close();
        }

        @Override
        public Map<String, Object> getProperties() {
            return delegate.getProperties();
        }

        @Override
        public Cache getCache() {
            return delegate.getCache();
        }

        @Override
        public PersistenceUnitUtil getPersistenceUnitUtil() {
            return delegate.getPersistenceUnitUtil();
        }

        @Override
        public void addNamedQuery(String name, Query query) {
            delegate.addNamedQuery(name, query);
        }

        @Override
        public <T> T unwrap(Class<T> cls) {
            return delegate.unwrap(cls);
        }

        @Override
        public <T> void addNamedEntityGraph(String graphName, EntityGraph<T> entityGraph) {
            delegate.addNamedEntityGraph(graphName, entityGraph);
        }
    }

    /** 模拟 Spring AbstractEntityManagerFactoryBean 生产的 EMF 代理（暴露 getNativeEntityManagerFactory）。 */
    public static class NativeEmfWrapper extends EmfWrapper {
        public NativeEmfWrapper(EntityManagerFactory delegate) {
            super(delegate);
        }

        public EntityManagerFactory getNativeEntityManagerFactory() {
            return delegate;
        }
    }

    /** 解包与 unwrap 均失败的包装，用于验证异常隔离。 */
    public static class FailingEmfWrapper extends EmfWrapper {
        public FailingEmfWrapper(EntityManagerFactory delegate) {
            super(delegate);
        }

        public EntityManagerFactory getNativeEntityManagerFactory() {
            throw new IllegalStateException("native EMF unavailable");
        }

        @Override
        public <T> T unwrap(Class<T> cls) {
            throw new IllegalStateException("unwrap unavailable");
        }
    }

    /** 模拟 LocalSessionFactoryBean 风格的 FactoryBean（仅通过 &bean 实例的 getObject() 暴露 SessionFactory）。 */
    public static class SessionFactoryFactoryBean implements FactoryBean<SessionFactory> {
        private final SessionFactory sessionFactory;

        public SessionFactoryFactoryBean(SessionFactory sessionFactory) {
            this.sessionFactory = sessionFactory;
        }

        @Override
        public SessionFactory getObject() {
            return sessionFactory;
        }

        @Override
        public Class<?> getObjectType() {
            return SessionFactory.class;
        }

        @Override
        public boolean isSingleton() {
            return true;
        }
    }
}
