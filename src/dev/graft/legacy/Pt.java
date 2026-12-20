package dev.graft.legacy;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * lunar-pace (diagnostics only): when a presented drawable appeared on screen, as the display reports it. Used by the
 * frame-time recorder; a missing or failing library only leaves that part of the report out.
 */
final class Pt {
	private static int state; // 0 not tried, 1 loaded, 2 failed

	private Pt() {
	}

	private static native void watch(long drawable, long tag);

	private static native int drain(long[] out);

	static boolean ready() {
		if (state == 0) {
			try (InputStream in = Pt.class.getResourceAsStream("/natives/libgraftpt.dylib")) {
				if (in == null) {
					throw new IllegalStateException("libgraftpt.dylib missing from the jar");
				}
				File f = File.createTempFile("libgraftpt", ".dylib");
				f.deleteOnExit();
				try (OutputStream out = new FileOutputStream(f)) {
					byte[] buf = new byte[65536];
					int n;
					while ((n = in.read(buf)) > 0) {
						out.write(buf, 0, n);
					}
				}
				System.load(f.getAbsolutePath());
				state = 1;
			} catch (Throwable t) {
				state = 2;
				MGL.LOG.warn("Graft: on-screen times not available: {}", t.toString());
			}
		}
		return state == 1;
	}

	/** Asks for the on-screen time of this drawable; call before it is presented. */
	static void mark(long drawable, long tag) {
		if (state == 1) {
			try {
				watch(drawable, tag);
			} catch (Throwable t) {
				state = 2;
			}
		}
	}

	/** Reported (tag, nanoseconds on the System.nanoTime clock; -1 = never shown) pairs; the number of pairs. */
	static int read(long[] out) {
		if (state != 1) {
			return 0;
		}
		try {
			return drain(out);
		} catch (Throwable t) {
			state = 2;
			return 0;
		}
	}
}
