package lab.watt.hotreload.examplespring;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class DemoService {

    @Value("${demo.greeting:hello}")
    private String greeting;

    public String greet() {
        return greeting + " v1";
    }
}