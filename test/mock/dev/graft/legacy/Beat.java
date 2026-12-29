package dev.graft.legacy;

/** TEST MOCK of dev.graft.legacy.Beat (never packaged): reports from {@link Sim}. */
final class Beat {
	private static long next = -1L;

	static boolean loaded() {
		return true;
	}

	static void watch0(long drawable, long tag) {
		Sim.tag = tag;
	}

	static void shown0(long[] out) {
		out[0] = -1L;
		synchronized (Sim.class) {
			for (int i = Sim.frames.size() - 1; i >= 0; i--) {
				if (Sim.frames.get(i)[1] <= System.nanoTime()) {
					out[0] = Sim.frames.get(i)[2];
					out[1] = Sim.frames.get(i)[1];
					return;
				}
			}
		}
	}

	static boolean battery0() {
		return false;
	}

	static boolean realtime0(long periodNs, long computeNs, long constraintNs) {
		return true;
	}
}
