package lab.watt.hotreload.agent;

import lab.watt.hotreload.core.AgentBootstrap;

import java.lang.instrument.Instrumentation;

/**
 * javaagent 入口：-javaagent:hotreload-agent.jar
 */
public final class HotReloadAgent {

    private HotReloadAgent() {
    }

    public static void premain(String agentArgs, Instrumentation instrumentation) {
        AgentBootstrap.start(instrumentation);
    }

    public static void agentmain(String agentArgs, Instrumentation instrumentation) {
        AgentBootstrap.start(instrumentation);
    }
}
