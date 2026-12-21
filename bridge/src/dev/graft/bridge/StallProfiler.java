package dev.graft.bridge;

import java.io.File;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;

/**
 * On-demand sampler of the game's render thread, for finding what a long frame spends its time in.
 *
 * <p>The game's JVM refuses external profilers (no attach mechanism), so this runs inside it. It does nothing
 * until {@code /tmp/graft-trace/profile} appears (content: seconds to record, default 30, at most 120). It then
 * takes the "Client thread" stack every 2 ms together with Graft's frame counter, groups the samples by frame,
 * and writes {@code /tmp/graft-trace/profile-<n>.txt}: what the frames longer than 25 ms were doing, next to
 * what ordinary frames were doing. Diagnostics only; nothing in the game depends on it.
 */
final class StallProfiler implements Runnable {
    private static final File DIRECTORY = new File("/tmp/graft-trace");
    private static final File TRIGGER = new File(DIRECTORY, "profile");
    private static final long INTERVAL_NANOS = 2_000_000L;
    private static final long LONG_FRAME_NANOS = 25_000_000L;
    private static final int MAX_DEPTH = 60;

    private final Instrumentation instrumentation;
    private int reports;

    private StallProfiler(Instrumentation instrumentation) {
        this.instrumentation = instrumentation;
    }

    static void install(Instrumentation instrumentation) {
        Thread thread = new Thread(new StallProfiler(instrumentation), "Graft bridge profiler");
        thread.setDaemon(true);
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    @Override
    public void run() {
        while (true) {
            try {
                Thread.sleep(500L);
                if (TRIGGER.isFile()) {
                    int seconds = readSeconds();
                    TRIGGER.delete();
                    this.record(seconds);
                }
            }
            catch (Throwable error) {
                AgentLog.log("profiler: " + error);
                TRIGGER.delete();
            }
        }
    }

    private static int readSeconds() {
        try {
            String text = new String(Files.readAllBytes(TRIGGER.toPath()), StandardCharsets.UTF_8).trim();
            return Math.max(1, Math.min(120, Integer.parseInt(text)));
        }
        catch (Throwable unreadable) {
            return 30;
        }
    }

    private static final class Sample {
        final int frame;
        final long time;
        final Thread.State state;
        final StackTraceElement[] stack;

        Sample(int frame, long time, Thread.State state, StackTraceElement[] stack) {
            this.frame = frame;
            this.time = time;
            this.state = state;
            this.stack = stack;
        }
    }

    private void record(int seconds) throws Exception {
        Thread client = null;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if ("Client thread".equals(thread.getName())) {
                client = thread;
            }
        }
        if (client == null) {
            AgentLog.log("profiler: no thread named Client thread");
            return;
        }
        Field frameNumber = null;
        for (Class<?> loaded : this.instrumentation.getAllLoadedClasses()) {
            if ("dev.graft.legacy.MGL".equals(loaded.getName())) {
                try {
                    frameNumber = loaded.getDeclaredField("frameNumber");
                    frameNumber.setAccessible(true);
                }
                catch (Throwable missing) {
                    frameNumber = null;
                }
            }
        }
        if (frameNumber == null) {
            AgentLog.log("profiler: Graft's frame counter is not available");
            return;
        }
        List<Sample> samples = new ArrayList<Sample>();
        long start = System.nanoTime();
        long end = start + seconds * 1_000_000_000L;
        long next = start;
        while (System.nanoTime() < end) {
            int frame = frameNumber.getInt(null);
            StackTraceElement[] stack = client.getStackTrace();
            samples.add(new Sample(frame, System.nanoTime(), client.getState(), stack));
            next += INTERVAL_NANOS;
            long wait = next - System.nanoTime();
            if (wait > 0L) {
                LockSupport.parkNanos(wait);
            }
            else {
                next = System.nanoTime();
            }
        }
        this.report(samples, seconds);
    }

    private void report(List<Sample> samples, int seconds) throws Exception {
        // Frame spans: from a frame's first sample to the next frame's first sample.
        List<int[]> ranges = new ArrayList<int[]>();
        int from = 0;
        for (int i = 1; i <= samples.size(); i++) {
            if (i == samples.size() || samples.get(i).frame != samples.get(from).frame) {
                ranges.add(new int[] {from, i});
                from = i;
            }
        }
        List<Sample> slow = new ArrayList<Sample>();
        List<Sample> normal = new ArrayList<Sample>();
        int slowFrames = 0;
        long slowNanos = 0L;
        for (int r = 0; r + 1 < ranges.size(); r++) {
            int[] range = ranges.get(r);
            long span = samples.get(ranges.get(r + 1)[0]).time - samples.get(range[0]).time;
            List<Sample> target = span >= LONG_FRAME_NANOS ? slow : normal;
            if (span >= LONG_FRAME_NANOS) {
                slowFrames++;
                slowNanos += span;
            }
            target.addAll(samples.subList(range[0], range[1]));
        }
        DIRECTORY.mkdirs();
        File output = new File(DIRECTORY, "profile-" + (this.reports++) + ".txt");
        try (PrintWriter out = new PrintWriter(output, "UTF-8")) {
            out.printf("render thread profile: %d samples in %d s, %d frames seen, %d frames of 25 ms or more (%.1f ms average, %.0f%% of the time)%n",
                    samples.size(), seconds, ranges.size(), slowFrames,
                    slowFrames == 0 ? 0.0 : slowNanos / 1e6 / slowFrames, slowNanos / 1e7 / seconds);
            out.println();
            section(out, "LONG FRAMES (25 ms or more)", slow, 45, 14);
            out.println();
            section(out, "ORDINARY FRAMES", normal, 20, 6);
        }
        AgentLog.log("profiler: wrote " + output);
    }

    private static void section(PrintWriter out, String title, List<Sample> samples, int methods, int stacks) {
        out.println("==== " + title + ": " + samples.size() + " samples");
        if (samples.isEmpty()) {
            return;
        }
        Map<String, Integer> states = new HashMap<String, Integer>();
        Map<String, Integer> self = new HashMap<String, Integer>();
        Map<String, Integer> inclusive = new HashMap<String, Integer>();
        Map<String, Integer> signatures = new HashMap<String, Integer>();
        for (Sample sample : samples) {
            add(states, String.valueOf(sample.state));
            StackTraceElement[] stack = sample.stack;
            if (stack.length == 0) {
                add(self, "(no Java frames)");
                continue;
            }
            add(self, name(stack[0]) + "  [" + sample.state + "]");
            Set<String> seen = new HashSet<String>();
            StringBuilder signature = new StringBuilder();
            for (int i = 0; i < stack.length && i < MAX_DEPTH; i++) {
                String name = name(stack[i]);
                if (seen.add(name)) {
                    add(inclusive, name);
                }
                if (i < 16) {
                    signature.append("\n        ").append(name).append(':').append(stack[i].getLineNumber());
                }
            }
            add(signatures, signature.toString());
        }
        out.println("thread states: " + top(states, 6, samples.size(), ", "));
        out.println("-- on top of the stack:");
        out.println("    " + top(self, 18, samples.size(), "\n    "));
        out.println("-- anywhere on the stack (each method once per sample):");
        out.println("    " + top(inclusive, methods, samples.size(), "\n    "));
        out.println("-- most common stacks (top 16 frames):");
        out.println("    " + top(signatures, stacks, samples.size(), "\n    "));
    }

    private static String name(StackTraceElement element) {
        return element.getClassName() + "." + element.getMethodName();
    }

    private static void add(Map<String, Integer> counts, String key) {
        Integer count = counts.get(key);
        counts.put(key, count == null ? 1 : count + 1);
    }

    private static String top(Map<String, Integer> counts, int limit, int total, String separator) {
        List<Map.Entry<String, Integer>> entries = new ArrayList<Map.Entry<String, Integer>>(counts.entrySet());
        Collections.sort(entries, new Comparator<Map.Entry<String, Integer>>() {
            @Override
            public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                return b.getValue() - a.getValue();
            }
        });
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < entries.size() && i < limit; i++) {
            if (i > 0) {
                text.append(separator);
            }
            text.append(String.format("%5.1f%%  %s", entries.get(i).getValue() * 100.0 / total, entries.get(i).getKey()));
        }
        return text.toString();
    }
}
