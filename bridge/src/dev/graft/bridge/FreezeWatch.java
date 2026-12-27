package dev.graft.bridge;

import java.io.File;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.util.Map;

/**
 * Writes down what every thread is doing and which locks it holds or waits for when the game has not finished a frame
 * for ten seconds: {@code /tmp/graft-trace/freeze-<time>.txt}, at most three per run. A frozen game tells nothing by
 * itself, because its JVM can be asked for nothing from outside. Diagnostics only; nothing in the game depends on it.
 */
final class FreezeWatch implements Runnable {
    private static final long FROZEN_NANOS = 10_000_000_000L;
    private static final int MOST = 3;

    private final Instrumentation instrumentation;

    private FreezeWatch(Instrumentation instrumentation) {
        this.instrumentation = instrumentation;
    }

    static void install(Instrumentation instrumentation) {
        if ("false".equalsIgnoreCase(System.getProperty("graft.bridge.freezeWatch"))) {
            return;
        }
        Thread thread = new Thread(new FreezeWatch(instrumentation), "Graft bridge freeze watch");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void run() {
        Field frames = null;
        int last = 0;
        int written = 0;
        long since = 0L;
        boolean told = false;
        while (written < MOST) {
            try {
                Thread.sleep(frames == null ? 5000L : 1000L);
                if (frames == null) {
                    frames = FrameCounter.find(this.instrumentation);
                    continue;
                }
                int now = frames.getInt(null);
                long time = System.nanoTime();
                if (now != last || now == 0 || since == 0L) {
                    last = now;
                    since = time;
                    told = false;
                }
                else if (!told && time - since > FROZEN_NANOS) {
                    told = true;
                    ++written;
                    File file = new File("/tmp/graft-trace", "freeze-" + System.currentTimeMillis() + ".txt");
                    write(file, now);
                    AgentLog.log("no frame for ten seconds: wrote " + file);
                }
            }
            catch (Throwable error) {
                AgentLog.log("freeze watch: " + error);
                return;
            }
        }
    }

    static void write(File file, int frame) throws Exception {
        file.getParentFile().mkdirs();
        try (PrintWriter out = new PrintWriter(file, "UTF-8")) {
            out.println("no frame for ten seconds after frame " + frame);
            try {
                locks(out);
            }
            catch (Throwable error) { // a Java without the management classes
                out.println(error);
                for (Map.Entry<Thread, StackTraceElement[]> thread : Thread.getAllStackTraces().entrySet()) {
                    out.println();
                    out.println(thread.getKey().getName() + "  " + thread.getKey().getState());
                    for (StackTraceElement at : thread.getValue()) {
                        out.println("    " + at);
                    }
                }
            }
        }
    }

    private static void locks(PrintWriter out) {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        long[] stuck = bean.findDeadlockedThreads(); // only sees locks, not waits for a queue
        out.println("deadlocked: " + (stuck == null ? "none that Java can see" : java.util.Arrays.toString(stuck)));
        for (ThreadInfo thread : bean.dumpAllThreads(true, true)) {
            out.println();
            out.println(thread.getThreadName() + "  #" + thread.getThreadId() + "  " + thread.getThreadState()
                    + (thread.getLockName() == null ? "" : "  on " + thread.getLockName())
                    + (thread.getLockOwnerName() == null ? "" : ", held by " + thread.getLockOwnerName()));
            StackTraceElement[] stack = thread.getStackTrace();
            for (int i = 0; i < stack.length; ++i) {
                out.println("    " + stack[i]);
                for (MonitorInfo held : thread.getLockedMonitors()) {
                    if (held.getLockedStackDepth() == i) {
                        out.println("      holds " + held);
                    }
                }
            }
            for (LockInfo held : thread.getLockedSynchronizers()) {
                out.println("    holds " + held);
            }
        }
    }
}
