package lab.watt.hotreload.plugin.spring;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 重定义接口（MyBatis Mapper / OpenFeign 客户端等由 FactoryBean 产出的接口代理 Bean）时，
 * Spring 插件不得因接口本身没有 @Component 注解而注销其 Bean 定义；
 * 该 Bean 应被重建，接口代理仍可正常获取。
 */
class SpringInterfaceBeanRetentionTest {

    public interface MapperLike {
        String find();
    }

    public static class MapperLikeFactoryBean implements FactoryBean<MapperLike> {
        @Override
        public MapperLike getObject() {
            return (MapperLike) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{MapperLike.class}, (proxy, method, args) -> "mapped");
        }

        @Override
        public Class<?> getObjectType() {
            return MapperLike.class;
        }

        @Override
        public boolean isSingleton() {
            return true;
        }
    }

    @Test
    void interfaceBackedBeanDefinitionIsNotRemovedWhenInterfaceRedefined() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            DefaultListableBeanFactory factory = (DefaultListableBeanFactory) context.getBeanFactory();
            RootBeanDefinition definition = new RootBeanDefinition(MapperLikeFactoryBean.class);
            factory.registerBeanDefinition("mapperLike", definition);
            context.refresh();
            SpringContextRegistry.registerContext(context);

            Object before = context.getBean("mapperLike");
            assertTrue(before instanceof MapperLike, "初始应能从 FactoryBean 取得接口代理");

            SpringBeanRefresher.refreshForClasses(List.of(MapperLike.class));

            assertTrue(factory.containsBeanDefinition("mapperLike"),
                    "重定义接口后不得注销接口代理 Bean 定义（如 MyBatis Mapper / Feign）");
            Object after = context.getBean("mapperLike");
            assertTrue(after instanceof MapperLike, "接口代理 Bean 应可继续获取");
        }
    }
}
