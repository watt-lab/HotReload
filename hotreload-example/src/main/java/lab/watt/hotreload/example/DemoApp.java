package lab.watt.hotreload.example;

/**
 * 冒烟示例：启动后周期性打印 Greeter 的结果，便于观察改代码后的热重载效果。
 */
public class DemoApp {

    public static void main(String[] args) throws Exception {
        System.out.println("DemoApp pid=" + ProcessHandle.current().pid());
        Greeter greeter = new Greeter();
        int ticks = 30;
        for (int i = 0; i < ticks; i++) {
            System.out.println("tick " + i + ": " + greeter.greet());
            System.out.flush();
            Thread.sleep(500L);
        }
    }
}
