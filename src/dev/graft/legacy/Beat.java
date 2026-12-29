package dev.graft.legacy;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** lunar-beat: natives/graftbeat.dylib (native/graftbeat.m), see MGL.beatOn. Loaded when that is first switched on. */
final class Beat {
	private static int state; // 0 = not tried yet, 1 = loaded, -1 = not available

	private Beat() {
	}

	static synchronized boolean loaded() {
		if (state == 0) {
			state = -1;
			try (InputStream in = Beat.class.getResourceAsStream("/natives/graftbeat.dylib")) {
				if (in == null) {
					throw new IOException("graftbeat.dylib is not in the jar");
				}
				Path file = Files.createTempFile("graftbeat", ".dylib");
				try {
					Files.copy(in, file, StandardCopyOption.REPLACE_EXISTING);
					System.load(file.toString());
				} finally {
					Files.deleteIfExists(file); // stays mapped
				}
				state = 1;
			} catch (Throwable t) {
				MGL.LOG.warn("Graft: frames are not started late: {}", t.toString());
			}
		}
		return state == 1;
	}

	static native void watch0(long drawable, long tag);

	static native void shown0(long[] out);

	/** The computer runs on its battery. */
	static native boolean battery0();

	static native boolean realtime0(long periodNs, long computeNs, long constraintNs);
}
