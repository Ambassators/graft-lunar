package dev.graft.legacy;

/** TEST MOCK of dev.graft.legacy.Win (never packaged): a 64x48 "window", no AppKit. */
public final class Win {
	public static int getWidth() {
		return 64;
	}

	public static int getHeight() {
		return 48;
	}

	public static boolean isCreated() {
		return false;
	}

	static void pump() {
	}

	static void pumpInput() {
	}
}
