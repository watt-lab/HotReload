package lab.watt.hotreload.agent;

import lab.watt.hotreload.core.AgentBootstrap;

import java.lang.instrument.Instrumentation;

/**
 * javaagent 入口：-javaagent:hotreload-agent.jar
 * 动态 attach 时可通过 agentArgs 传入以分号分隔的 key=value（如 hotreload.status-file=...）。
 */
public final class HotReloadAgent {

    private HotReloadAgent() {
    }

    public static void premain(String agentArgs, Instrumentation instrumentation) {
        applyArgs(agentArgs);
        AgentBootstrap.start(instrumentation);
    }

    public static void agentmain(String agentArgs, Instrumentation instrumentation) {
        applyArgs(agentArgs);
        AgentBootstrap.start(instrumentation);
    }

    private static void applyArgs(String agentArgs) {
        if (agentArgs == null || agentArgs.isBlank()) {
            return;
        }
        try {
            for (String pair : agentArgs.split("[;&]")) {
                int index = pair.indexOf('=');
                if (index > 0) {
                    System.setProperty(pair.substring(0, index).trim(), pair.substring(index + 1).trim());
                }
            }
        } catch (Throwable ignored) {
            // 参数解析失败不影响启动
        }
    }
}
