package lab.watt.hotreload.examplespring;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DemoScheduled {

    private int count = 0;

    @Scheduled(fixedDelay = 1000)
    public void tick() {
        count++;
        System.out.println("sched tick " + count + " v1");
    }
}