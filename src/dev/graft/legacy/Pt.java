package dev.graft.legacy;

/** Optional display timing and macOS quit handling. */
final class Pt {
	static {
		NativeLibraries.ensureLoaded();
	}

	private static volatile boolean timingFailed;

	private Pt() {
	}

	private static native void watch(long drawable, long tag);

	private static native int drain(long[] out);

	private static native boolean quitHook0();

	private static native boolean quitAsked0();

	private static boolean quitHooked;

	/** lunar-quit (see native/graftpt.m): from now on a quit request only raises the flag quitAsked() reads. */
	static boolean quitHook() {
		if (!quitHooked) {
			try {
				quitHooked = quitHook0();
			} catch (Throwable t) {
				MGL.LOG.warn("Graft: quit hook not available: {}", t.toString());
			}
		}
		return quitHooked;
	}

	static boolean quitAsked() {
		return quitHooked && quitAsked0();
	}

	/** Asks for the on-screen time of this drawable; call before it is presented. */
	static void mark(long drawable, long tag) {
		if (!timingFailed) {
			try {
				watch(drawable, tag);
			} catch (Throwable t) {
				timingFailed = true;
			}
		}
	}

	/** Reported (tag, nanoseconds on the System.nanoTime clock; -1 = never shown) pairs; the number of pairs. */
	static int read(long[] out) {
		if (timingFailed) {
			return 0;
		}
		try {
			return drain(out);
		} catch (Throwable t) {
			timingFailed = true;
			return 0;
		}
	}
}
