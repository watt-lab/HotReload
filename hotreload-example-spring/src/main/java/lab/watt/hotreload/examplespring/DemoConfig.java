package lab.watt.hotreload.examplespring;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.ImportResource;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
@ImportResource("classpath:beans.xml")
public class DemoConfig {

    @Bean
    public String demoTag() {
        return "tag-v1";
    }
}
