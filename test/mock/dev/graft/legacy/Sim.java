package dev.graft.legacy;

import java.util.HashMap;
import java.util.Map;

/**
 * TEST MOCK: a 120 Hz display behind the layer. A frame handed over by 0.85 ms after a refresh is on screen one refresh
 * later (what the game measured in fullscreen), one a refresh, three drawables, each back 1 ms after the next is shown.
 */
final class Sim {
	static final long P = 8333333L, LATCH = 850000L;
	static volatile boolean on;
	static long start, lastShown; // lastShown: a refresh number
	static final Map<Long, Integer> refs = new HashMap<Long, Integer>(); // references to drawables that are not presented
	static final java.util.ArrayDeque<Long> back = new java.util.ArrayDeque<Long>(); // when each presented one comes back
	static final java.util.List<long[]> frames = new java.util.ArrayList<long[]>(); // hand-over, on screen
	static long tag = -1L, tagShown;
	static int badRelease, most;
	private static long next = 1L << 40;
	static long key = 0L; // of the last valueForKey:
	static final Map<Long, String> strings = new HashMap<Long, String>();

	static synchronized void begin() {
		on = true;
		start = System.nanoTime();
		lastShown = 0L;
		refs.clear();
		back.clear();
		frames.clear();
		tag = -1L;
		badRelease = most = 0;
	}

	static long nextDrawable() {
		for (;;) {
			synchronized (Sim.class) {
				long now = System.nanoTime();
				while (!back.isEmpty() && back.peek() <= now) {
					back.poll();
				}
				if (refs.size() + back.size() < 3) {
					refs.put(next += 16L, 0);
					most = Math.max(most, refs.size());
					return next;
				}
			}
			java.util.concurrent.locks.LockSupport.parkNanos(50000L);
		}
	}

	static synchronized void retain(long d, int n) {
		Integer r = refs.get(d);
		if (r != null) {
			if (r + n < 0) {
				badRelease++;
			}
			refs.put(d, r + n);
			if (n < 0 && r + n == 0) {
				refs.remove(d); // never presented: back at once
			}
		}
	}

	static synchronized void present(long d) {
		long now = System.nanoTime();
		refs.remove(d);
		long k = Math.floorDiv(now - start - LATCH + P - 1L, P) + 1L;
		lastShown = Math.max(k, lastShown + 1L);
		long shown = start + lastShown * P;
		frames.add(new long[] {now, shown, tag});
		back.add(shown + P + 1000000L);
	}

	static synchronized String number(long k) {
		String s = strings.get(k);
		long now = System.nanoTime();
		return s == null ? "0" : String.valueOf((s.equals("systemUptime") ? now : start + (now - start) / P * P) / 1e9);
	}
}
