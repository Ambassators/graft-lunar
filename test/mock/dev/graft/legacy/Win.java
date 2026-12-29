package dev.graft.legacy;

/** TEST MOCK of dev.graft.legacy.Win (never packaged): a 64x48 "window", no AppKit. */
public final class Win {
	static int width = 64;
	static boolean created;

	public static int getWidth() {
		return width;
	}

	public static int getHeight() {
		return 48;
	}

	public static boolean isCreated() {
		return created;
	}

	public static boolean isActive() {
		return true;
	}

	static void pump() {
	}

	static void pumpInput() {
	}
}
