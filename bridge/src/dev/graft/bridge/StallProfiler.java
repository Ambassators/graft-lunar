package dev.graft.bridge;

import java.io.File;
import java.io.PrintWriter;
import java.lang.instrument.Instrumentation;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;

/**
 * On-demand sampler of the game's render thread, for finding what a long frame spends its time in.
 *
 * <p>The game's JVM refuses external profilers (no attach mechanism), so this runs inside it. It does nothing
 * until {@code /tmp/graft-trace/profile} appears (content: seconds to record, default 30, at most 120,
 * and optionally the shortest frame to call slow in ms, in place of the rule below). It then
 * takes the "Client thread" stack every millisecond together with Graft's frame counter, groups the samples by frame,
 * and writes {@code /tmp/graft-trace/profile-<n>.txt}: each slow frame (at least 8 ms and two and a half times the
 * usual one) with what it waited for or was doing, then what the slow and the ordinary frames did as a whole.
 * A frame's time that is neither garbage collection nor processor time of the thread is time it had to wait. Diagnostics only; nothing in the game depends on it.
 */
final class StallProfiler implements Runnable {
    private static final File DIRECTORY = new File("/tmp/graft-trace");
    private static final File TRIGGER = new File(DIRECTORY, "profile");
    private static final long INTERVAL_NANOS = 1_000_000L;
    private static final long LONG_FRAME_NANOS = 8_000_000L; // at least;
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
                    int[] request = readRequest();
                    TRIGGER.delete();
                    this.record(request[0], request[1]);
                }
            }
            catch (Throwable error) {
                AgentLog.log("profiler: " + error);
                TRIGGER.delete();
            }
        }
    }

    /** Seconds to record, and the shortest slow frame in ms (0 = by the usual frame). */
    private static int[] readRequest() {
        int[] request = {30, 0};
        try {
            String[] text = new String(Files.readAllBytes(TRIGGER.toPath()), StandardCharsets.UTF_8).trim().split("\\s+");
            request[0] = Math.max(1, Math.min(120, Integer.parseInt(text[0])));
            request[1] = text.length < 2 ? 0 : Math.max(0, Integer.parseInt(text[1]));
        }
        catch (Throwable unreadable) {
            // the defaults
        }
        return request;
    }

    private static final class Sample {
        final int frame;
        final long time;
        final Thread.State state;
        final StackTraceElement[] stack;
        final long cpu; // processor time of the thread so far, ns
        final long gc; // time in collections so far, ms

        Sample(int frame, long time, Thread.State state, StackTraceElement[] stack, long cpu, long gc) {
            this.frame = frame;
            this.time = time;
            this.state = state;
            this.stack = stack;
            this.cpu = cpu;
            this.gc = gc;
        }
    }

    private void record(int seconds, int slowMillis) throws Exception {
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
        Field frameNumber = FrameCounter.find(this.instrumentation);
        if (frameNumber == null) {
            AgentLog.log("profiler: Graft's frame counter is not available");
            return;
        }
        List<Sample> samples = new ArrayList<Sample>();
        long start = System.nanoTime();
        long end = start + seconds * 1_000_000_000L;
        long next = start;
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        List<GarbageCollectorMXBean> collectors = ManagementFactory.getGarbageCollectorMXBeans();
        while (System.nanoTime() < end) {
            int frame = frameNumber.getInt(null);
            StackTraceElement[] stack = client.getStackTrace();
            long gc = 0L;
            for (int i = 0; i < collectors.size(); i++) {
                gc += Math.max(0L, collectors.get(i).getCollectionTime());
            }
            samples.add(new Sample(frame, System.nanoTime(), client.getState(), stack, threads.getThreadCpuTime(client.getId()), gc));
            next += INTERVAL_NANOS;
            long wait = next - System.nanoTime();
            if (wait > 0L) {
                LockSupport.parkNanos(wait);
            }
            else {
                next = System.nanoTime();
            }
        }
        this.report(samples, seconds, slowMillis);
    }

    private void report(List<Sample> samples, int seconds, int slowMillis) throws Exception {
        // Frame spans: from a frame's first sample to the next frame's first sample.
        List<int[]> ranges = new ArrayList<int[]>();
        int from = 0;
        for (int i = 1; i <= samples.size(); i++) {
            if (i == samples.size() || samples.get(i).frame != samples.get(from).frame) {
                ranges.add(new int[] {from, i});
                from = i;
            }
        }
        long[] spans = new long[Math.max(1, ranges.size() - 1)];
        for (int r = 0; r + 1 < ranges.size(); r++) {
            spans[r] = samples.get(ranges.get(r + 1)[0]).time - samples.get(ranges.get(r)[0]).time;
        }
        long[] sorted = spans.clone();
        Arrays.sort(sorted);
        final long limit = slowMillis > 0 ? slowMillis * 1_000_000L : Math.max(LONG_FRAME_NANOS, sorted[sorted.length / 2] * 5L / 2L);
        List<long[]> worst = new ArrayList<long[]>(); // {range, span}
        List<Sample> slow = new ArrayList<Sample>();
        List<Sample> normal = new ArrayList<Sample>();
        int slowFrames = 0;
        long slowNanos = 0L;
        for (int r = 0; r + 1 < ranges.size(); r++) {
            int[] range = ranges.get(r);
            long span = spans[r];
            List<Sample> target = span >= limit ? slow : normal;
            if (span >= limit) {
                worst.add(new long[] {r, span});
                slowFrames++;
                slowNanos += span;
            }
            target.addAll(samples.subList(range[0], range[1]));
        }
        DIRECTORY.mkdirs();
        File output = new File(DIRECTORY, "profile-" + (this.reports++) + ".txt");
        try (PrintWriter out = new PrintWriter(output, "UTF-8")) {
            out.printf("render thread profile: %d samples in %d s, %d frames seen, usual frame %.1f ms, %d frames of %.1f ms or more (%.1f ms average, %.0f%% of the time)%n",
                    samples.size(), seconds, ranges.size(), sorted[sorted.length / 2] / 1e6, slowFrames, limit / 1e6,
                    slowFrames == 0 ? 0.0 : slowNanos / 1e6 / slowFrames, slowNanos / 1e7 / seconds);
            out.println();
            Collections.sort(worst, new Comparator<long[]>() {
                @Override
                public int compare(long[] a, long[] b) {
                    return Long.compare(b[1], a[1]);
                }
            });
            out.println("==== EACH SLOW FRAME, longest first (at most 60)");
            out.println("      at s  frame ms    cpu ms     gc ms  what most of its samples have in common");
            for (int i = 0; i < worst.size() && i < 60; i++) {
                int r = (int)worst.get(i)[0];
                int[] range = ranges.get(r);
                Sample first = samples.get(range[0]);
                Sample after = samples.get(ranges.get(r + 1)[0]);
                out.printf("%10.2f%10.1f%10.1f%10d  %s%n", (first.time - samples.get(0).time) / 1e9, worst.get(i)[1] / 1e6,
                        (after.cpu - first.cpu) / 1e6, after.gc - first.gc, cause(samples.subList(range[0], range[1])));
            }
            out.println();
            section(out, "SLOW FRAMES", slow, 45, 14);
            out.println();
            section(out, "ORDINARY FRAMES", normal, 20, 6);
        }
        AgentLog.log("profiler: wrote " + output);
    }

    /** The innermost methods that at least half of these samples are in, from the inside out. */
    private static String cause(List<Sample> samples) {
        Map<String, Integer> counts = new HashMap<String, Integer>();
        StackTraceElement[] deepest = new StackTraceElement[0];
        for (Sample sample : samples) {
            Set<String> seen = new HashSet<String>();
            for (StackTraceElement element : sample.stack) {
                if (seen.add(name(element))) {
                    add(counts, name(element));
                }
            }
        }
        int best = -1;
        for (Sample sample : samples) { // the stack that goes deepest within what is shared
            int shared = 0;
            for (StackTraceElement element : sample.stack) {
                if (counts.get(name(element)) * 2 >= samples.size()) {
                    shared++;
                }
            }
            if (shared > best) {
                best = shared;
                deepest = sample.stack;
            }
        }
        StringBuilder text = new StringBuilder();
        int named = 0;
        for (StackTraceElement element : deepest) {
            if (counts.get(name(element)) * 2 >= samples.size() && named < 7) {
                text.append(named++ == 0 ? "" : " < ").append(name(element));
            }
        }
        return named == 0 ? "(nothing in common)" : text.toString();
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
