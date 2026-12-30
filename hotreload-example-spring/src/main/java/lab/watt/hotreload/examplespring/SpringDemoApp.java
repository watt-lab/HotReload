package lab.watt.hotreload.examplespring;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Spring 热重载示例：周期性打印 Bean 输出、配置值以及新注册 Bean 的状态。
 */
@SpringBootApplication
public class SpringDemoApp {

    public static void main(String[] args) throws Exception {
        ConfigurableApplicationContext context = SpringApplication.run(SpringDemoApp.class, args);
        System.out.println("SpringDemoApp pid=" + ProcessHandle.current().pid());
        for (int i = 0; i < 40; i++) {
            // 每轮重新从容器取 Bean，便于观察 Bean 重建 / 配置刷新后的效果
            DemoService service = context.getBean(DemoService.class);
            String newBean;
            try {
                newBean = context.containsBean("newService")
                        ? "newService=" + context.getBean("newService").getClass().getSimpleName()
                        : "newService=off";
            } catch (Throwable t) {
                newBean = "newService=err:" + t.getClass().getSimpleName();
            }
            System.out.println("tick " + i
                    + " | greet=" + service.greet()
                    + " | " + newBean
                    + " | demoExtra=" + (context.containsBean("demoExtra") ? "on" : "off")
                    + " | xmlBean=" + (context.containsBean("xmlBean") ? context.getBean("xmlBean") : "off"));
            System.out.flush();
            Thread.sleep(500L);
        }
    }
}