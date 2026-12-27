package dev.graft.bridge;

import java.lang.instrument.Instrumentation;

/**
 * Agent entry point of the bridge jar.
 *
 * <p>That jar holds the Graft bridge and the Forge handshake fix and nothing
 * else: no client, no Forge mod, no {@code mcmod.info}. It is what makes the
 * third-party Graft renderer work on Lunar Client 1.8.9.
 */
public final class BridgeAgent {
    private BridgeAgent() {
    }

    public static void premain(String arguments, Instrumentation instrumentation) {
        start("premain", instrumentation);
    }

    public static void agentmain(String arguments, Instrumentation instrumentation) {
        start("agentmain", instrumentation);
    }

    private static void start(String mode, Instrumentation instrumentation) {
        try {
            AgentLog.log("graft bridge agent loaded via " + mode + " (bridge only, no client)");
            // Lunar's web UI only draws under Graft with its CPU renderer. The launcher rewrites the profile's JVM
            // arguments and has dropped the flag before, so it is set here, ahead of anything in Lunar reading it.
            if (System.getProperty("lunar.webosr.renderer") == null) {
                System.setProperty("lunar.webosr.renderer", "CUSTOM");
                AgentLog.log("graft bridge: lunar.webosr.renderer was not set, using CUSTOM");
            }
            GraftBridge.install(instrumentation);
            FmlHandshakeFix.install(instrumentation);
            RenderFixes.install(instrumentation);
            StallProfiler.install(instrumentation);
            FreezeWatch.install(instrumentation);
            DebugMods.install(instrumentation);
        }
        catch (Throwable error) {
            // An agent that throws from premain aborts JVM startup; never do that.
            AgentLog.log("graft bridge agent start failed", error);
        }
    }
}
