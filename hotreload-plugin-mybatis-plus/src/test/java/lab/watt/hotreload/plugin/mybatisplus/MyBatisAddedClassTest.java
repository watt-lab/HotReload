package lab.watt.hotreload.plugin.mybatisplus;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.TableInfo;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import lab.watt.hotreload.api.ClassFilesAddedEvent;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.datasource.pooled.PooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.defaults.DefaultSqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 新增类文件事件（onClassFilesAdded -> handleAdded）驱动的 Mapper / 实体自动注册回归测试。
 */
class MyBatisAddedClassTest {

    private final List<Configuration> registered = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Configuration configuration : registered) {
            MyBatisConfigurations.remove(configuration);
        }
        registered.clear();
        TableInfoHelper.remove(AddedEntity.class);
        TableInfoHelper.remove(BaseEntity.class);
        TableInfoHelper.remove(BatchEntity.class);
    }

    @Test
    void registersAddedMapperInterfaceAndExecutesAnnotationSql() {
        Configuration configuration = register(mpConfiguration("added_mapper"));

        MyBatisMapperReloader.handleAdded(List.of(AddedMapper.class.getName()));

        assertTrue(configuration.getMapperRegistry().hasMapper(AddedMapper.class));
        String statementId = AddedMapper.class.getName() + ".selectOne";
        assertTrue(configuration.hasStatement(statementId));
        MappedStatement statement = configuration.getMappedStatement(statementId);
        assertEquals("select 1", statement.getBoundSql(null).getSql().trim());

        SqlSessionFactory factory = new DefaultSqlSessionFactory(configuration);
        try (SqlSession session = factory.openSession()) {
            AddedMapper mapper = session.getMapper(AddedMapper.class);
            assertEquals(Integer.valueOf(1), mapper.selectOne());
        }
    }

    @Test
    void registersBaseMapperSubInterfaceWithInjectedCrudStatements() {
        Configuration configuration = register(mpConfiguration("base_mapper"));

        MyBatisMapperReloader.handleAdded(List.of(AddedBaseMapper.class.getName()));

        assertTrue(configuration.getMapperRegistry().hasMapper(AddedBaseMapper.class));
        String namespace = AddedBaseMapper.class.getName();
        assertTrue(configuration.hasStatement(namespace + ".selectById"));
        assertTrue(configuration.hasStatement(namespace + ".insert"));
        assertTrue(configuration.hasStatement(namespace + ".updateById"));
        assertTrue(configuration.hasStatement(namespace + ".deleteById"));
        assertTrue(configuration.hasStatement(namespace + ".selectList"));

        TableInfo tableInfo = TableInfoHelper.getTableInfo(BaseEntity.class);
        assertNotNull(tableInfo);
        assertEquals("t_base", tableInfo.getTableName());

        MappedStatement selectById = configuration.getMappedStatement(namespace + ".selectById");
        String sql = selectById.getBoundSql(null).getSql();
        assertTrue(sql.contains("t_base"));
        assertTrue(sql.contains("base_name"));

        // 重复注册同一 BaseMapper：需清理注入缓存后仍能重新注入 CRUD 语句
        MyBatisMapperReloader.handleAdded(List.of(AddedBaseMapper.class.getName()));
        assertTrue(configuration.getMapperRegistry().hasMapper(AddedBaseMapper.class));
        assertTrue(configuration.hasStatement(namespace + ".selectById"));
        assertTrue(configuration.hasStatement(namespace + ".insert"));
    }

    @Test
    void registersAddedClassAcrossAllRecordedConfigurations() {
        Configuration first = register(mpConfiguration("multiple_first"));
        Configuration second = register(mpConfiguration("multiple_second"));

        MyBatisMapperReloader.handleAdded(List.of(AddedMapper.class.getName()));

        String statementId = AddedMapper.class.getName() + ".selectOne";
        assertTrue(first.getMapperRegistry().hasMapper(AddedMapper.class));
        assertTrue(first.hasStatement(statementId));
        assertTrue(second.getMapperRegistry().hasMapper(AddedMapper.class));
        assertTrue(second.hasStatement(statementId));
    }

    @Test
    void initializesTableInfoForAddedEntity() {
        Configuration configuration = register(mpConfiguration("entity"));

        MyBatisMapperReloader.handleAdded(List.of(AddedEntity.class.getName()));

        TableInfo tableInfo = TableInfoHelper.getTableInfo(AddedEntity.class);
        assertNotNull(tableInfo);
        assertEquals("t_added", tableInfo.getTableName());
        assertEquals("id", tableInfo.getKeyColumn());
        assertEquals("id", tableInfo.getKeyProperty());
        assertTrue(tableInfo.getFieldList().stream()
                .anyMatch(field -> "name".equals(field.getProperty()) && "full_name".equals(field.getColumn())));
        assertFalse(configuration.getMapperRegistry().hasMapper(AddedEntity.class));
    }

    @Test
    void processesEntityBeforeMapperWhenSameBatchContainsBoth() {
        Configuration configuration = register(mpConfiguration("batch"));

        // 故意把 Mapper 类名放在实体前面，验证批量处理仍先建 TableInfo 再注入 Mapper CRUD
        MyBatisMapperReloader.handleAdded(List.of(BatchMapper.class.getName(), BatchEntity.class.getName()));

        assertTrue(configuration.getMapperRegistry().hasMapper(BatchMapper.class));
        String namespace = BatchMapper.class.getName();
        assertTrue(configuration.hasStatement(namespace + ".selectById"));

        TableInfo tableInfo = TableInfoHelper.getTableInfo(BatchEntity.class);
        assertNotNull(tableInfo);
        assertEquals("t_batch", tableInfo.getTableName());
        assertTrue(tableInfo.getFieldList().stream()
                .anyMatch(field -> "name".equals(field.getProperty()) && "nick_name".equals(field.getColumn())));

        MappedStatement selectById = configuration.getMappedStatement(namespace + ".selectById");
        assertTrue(selectById.getBoundSql(null).getSql().contains("nick_name"));
    }

    @Test
    void skipsNonTargetAndUnloadableClassesWithoutBreakingExistingMappers() {
        Configuration configuration = register(mpConfiguration("skip"));
        MyBatisMapperReloader.handleAdded(List.of(AddedMapper.class.getName()));
        String existingId = AddedMapper.class.getName() + ".selectOne";
        assertTrue(configuration.getMapperRegistry().hasMapper(AddedMapper.class));
        assertTrue(configuration.hasStatement(existingId));

        MyBatisMapperReloader.handleAdded(null);
        MyBatisMapperReloader.handleAdded(List.of());
        MyBatisMapperReloader.handleAdded(Arrays.asList(
                "no.such.ClassName",
                "",
                "   ",
                null,
                PlainClass.class.getName(),
                AddedMapper.class.getName()));
        // 同一批重复类名 / 重复事件均安全跳过或重新注册，不破坏已有 Mapper
        MyBatisMapperReloader.handleAdded(List.of(AddedMapper.class.getName(), AddedMapper.class.getName()));

        assertTrue(configuration.getMapperRegistry().hasMapper(AddedMapper.class));
        assertTrue(configuration.hasStatement(existingId));
        try (SqlSession session = new DefaultSqlSessionFactory(configuration).openSession()) {
            assertEquals(Integer.valueOf(1), session.getMapper(AddedMapper.class).selectOne());
        }
    }

    @Test
    void registersAddedMapperWithPlainMyBatisConfiguration() {
        Configuration configuration = register(plainConfiguration("pure_mybatis"));

        MyBatisMapperReloader.handleAdded(List.of(PureMyBatisAddedMapper.class.getName()));

        assertTrue(configuration.getMapperRegistry().hasMapper(PureMyBatisAddedMapper.class));
        String statementId = PureMyBatisAddedMapper.class.getName() + ".selectOne";
        assertTrue(configuration.hasStatement(statementId));
        MappedStatement statement = configuration.getMappedStatement(statementId);
        assertEquals("select 42", statement.getBoundSql(null).getSql().trim());

        try (SqlSession session = new DefaultSqlSessionFactory(configuration).openSession()) {
            assertEquals(Integer.valueOf(42), session.getMapper(PureMyBatisAddedMapper.class).selectOne());
        }

        // 模拟同名 mapper 再次新增/重载：清理 loadedResources 后应能重新解析注册
        MyBatisMapperReloader.handleAdded(List.of(PureMyBatisAddedMapper.class.getName()));
        assertTrue(configuration.hasStatement(statementId));
        assertTrue(configuration.getMapperRegistry().hasMapper(PureMyBatisAddedMapper.class));
    }

    @Test
    void pluginOnClassFilesAddedRegistersAddedMapperWhenActive() throws Exception {
        Configuration configuration = register(mpConfiguration("plugin_event"));
        MyBatisPlusReloadPlugin plugin = new MyBatisPlusReloadPlugin();
        Field active = MyBatisPlusReloadPlugin.class.getDeclaredField("active");
        active.setAccessible(true);
        active.setBoolean(plugin, true);

        plugin.onClassFilesAdded(new ClassFilesAddedEvent(List.of(AddedMapper.class.getName())));

        assertTrue(configuration.getMapperRegistry().hasMapper(AddedMapper.class));
        assertTrue(configuration.hasStatement(AddedMapper.class.getName() + ".selectOne"));
    }

    @Test
    void pluginOnClassFilesAddedIsNoOpWhenInactive() {
        Configuration configuration = register(mpConfiguration("plugin_inactive"));
        MyBatisPlusReloadPlugin plugin = new MyBatisPlusReloadPlugin();

        plugin.onClassFilesAdded(new ClassFilesAddedEvent(List.of(AddedMapper.class.getName())));

        assertFalse(configuration.getMapperRegistry().hasMapper(AddedMapper.class));
    }

    private Configuration register(Configuration configuration) {
        MyBatisConfigurations.register(configuration);
        registered.add(configuration);
        return configuration;
    }

    private static Configuration mpConfiguration(String database) {
        return new MybatisConfiguration(environment(database));
    }

    private static Configuration plainConfiguration(String database) {
        Configuration configuration = new Configuration();
        configuration.setEnvironment(environment(database));
        return configuration;
    }

    private static Environment environment(String database) {
        PooledDataSource dataSource = new PooledDataSource(
                "org.h2.Driver",
                "jdbc:h2:mem:hotreload_" + database + ";DB_CLOSE_DELAY=-1",
                "sa",
                "");
        return new Environment("test", new JdbcTransactionFactory(), dataSource);
    }

    @Mapper
    interface AddedMapper {
        @Select("select 1")
        Integer selectOne();
    }

    interface AddedBaseMapper extends BaseMapper<BaseEntity> {
    }

    @TableName("t_added")
    static class AddedEntity {

        @TableId(type = IdType.AUTO)
        private Long id;

        @TableField("full_name")
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    @TableName("t_base")
    static class BaseEntity {

        @TableId(type = IdType.AUTO)
        private Long id;

        @TableField("base_name")
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    interface BatchMapper extends BaseMapper<BatchEntity> {
    }

    @TableName("t_batch")
    static class BatchEntity {

        @TableId(type = IdType.AUTO)
        private Long id;

        @TableField("nick_name")
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    static class PlainClass {
        private String value;

        public String getValue() {
            return value;
        }

        public void setValue(String value) {
            this.value = value;
        }
    }
}

@Mapper
interface PureMyBatisAddedMapper {

    @Select("select 42")
    Integer selectOne();
}
