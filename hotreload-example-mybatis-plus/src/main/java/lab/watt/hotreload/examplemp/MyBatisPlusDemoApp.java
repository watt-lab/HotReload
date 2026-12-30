package lab.watt.hotreload.examplemp;

import lab.watt.hotreload.examplemp.entity.User;
import lab.watt.hotreload.examplemp.mapper.UserAnnoMapper;
import lab.watt.hotreload.examplemp.mapper.UserMapper;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * MyBatis-Plus 热重载示例：周期性打印 XML 自定义查询、注解 SQL 查询与 BaseMapper CRUD 结果。
 */
@SpringBootApplication
public class MyBatisPlusDemoApp {

    public static void main(String[] args) throws Exception {
        ConfigurableApplicationContext context = SpringApplication.run(MyBatisPlusDemoApp.class, args);
        System.out.println("MyBatisPlusDemoApp pid=" + ProcessHandle.current().pid());
        UserMapper mapper = context.getBean(UserMapper.class);
        UserAnnoMapper annoMapper = context.getBean(UserAnnoMapper.class);
        for (int i = 0; i < 600; i++) {
            String tag;
            try {
                tag = mapper.findTag();
            } catch (Throwable t) {
                tag = "err:" + t.getClass().getSimpleName();
            }
            String annoTag;
            try {
                annoTag = annoMapper.annoTag();
            } catch (Throwable t) {
                annoTag = "err:" + t.getClass().getSimpleName();
            }
            String byId;
            try {
                User user = mapper.selectById(1L);
                byId = user == null ? "null" : user.getName() + "/" + user.getAge();
            } catch (Throwable t) {
                byId = "err:" + t.getClass().getSimpleName();
            }
            System.out.println("tick " + i + " | tag=" + tag + " | annoTag=" + annoTag + " | selectById=" + byId);
            System.out.flush();
            Thread.sleep(500L);
        }
    }
}
