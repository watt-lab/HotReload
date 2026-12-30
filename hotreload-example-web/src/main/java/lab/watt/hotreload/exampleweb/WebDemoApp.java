package lab.watt.hotreload.exampleweb;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.servlet.handler.AbstractHandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.TreeSet;

/**
 * Spring Boot Web 示例：周期性打印已注册的 MVC 路由，并发布事件供 @EventListener 监听。
 */
@SpringBootApplication
public class WebDemoApp {

    public static void main(String[] args) throws Exception {
        ConfigurableApplicationContext context = SpringApplication.run(WebDemoApp.class, args);
        System.out.println("WebDemoApp pid=" + ProcessHandle.current().pid());
        RequestMappingHandlerMapping mapping = context.getBean(RequestMappingHandlerMapping.class);
        for (int i = 0; i < 60; i++) {
            TreeSet<String> routes = new TreeSet<>();
            mapping.getHandlerMethods().keySet().forEach(info -> routes.addAll(info.getPatternValues()));
            System.out.println("tick " + i + " | routes=" + routes);
            context.publishEvent(new DemoEvent("ping-" + i));
            System.out.flush();
            Thread.sleep(500L);
        }
    }
}