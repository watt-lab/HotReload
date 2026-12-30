package lab.watt.hotreload.exampleweb;

import org.springframework.stereotype.Component;
import org.springframework.context.event.EventListener;

@Component
public class DemoListener {

    @EventListener
    public void onEvent(DemoEvent event) {
        System.out.println("event heard v1: " + event.getMessage());
    }
}