package dev.graft.legacy;

import org.lwjgl.input.Keyboard;

import java.util.ArrayDeque;

/** org.lwjgl.input.Keyboard on Graft's window (events arrive through {@link Win#pump}). */
public final class Keys {
	private static final boolean[] down = new boolean[256];
	private static final ArrayDeque<long[]> queue = new ArrayDeque<long[]>();
	private static boolean repeat;
	private static boolean freecamPress;

	// Retain a short tap even when both native events arrive in one tick.
	static boolean takeFreecamPress() {
		boolean pressed = freecamPress;
		freecamPress = false;
		return pressed;
	}
	private static long[] current = new long[5];

	static void event(int key, boolean state, char ch, boolean isRepeat) {
		if (isRepeat && !repeat) {
			return;
		}
		// lunar-compat: the native side flips a modifier key's state on every flagsChanged event, so a modifier pressed in
		// one app and released in another (Cmd+Tab) stays inverted for good. The real state comes from NSEvent instead.
		int k = key & 255;
		int group = modifierGroup(k);
		if (group >= 0) {
			long flags = modifierFlags();
			if (flags >= 0L) {
				int left = MODIFIERS[group][0], right = MODIFIERS[group][1];
				if ((flags & MODIFIER_MASKS[group]) == 0L) {
					release(left == k ? right : left);
					state = false;
				} else if (!state && !down[left == k ? right : left]) {
					state = true; // one key of the pair is held and it is not the other one
				}
			}
		} else if (state) {
			releaseStaleModifiers();
		}
		if (group >= 0 && down[k] == state) {
			return; // lunar-compat: nothing changed for this modifier key
		}
		if (key == Keyboard.KEY_J && state && !down[k] && !isRepeat) {
			freecamPress = true;
		}
		down[k] = state;
		queue.add(new long[] {key, state ? 1 : 0, ch, isRepeat ? 1 : 0, System.nanoTime()});
	}

	// lunar-compat: left/right LWJGL key codes of shift, control, option and command, and their NSEventModifierFlag bits.
	private static final int[][] MODIFIERS = {{42, 54}, {29, 157}, {56, 184}, {219, 220}};
	private static final long[] MODIFIER_MASKS = {1L << 17, 1L << 18, 1L << 19, 1L << 20};
	private static long nsEvent, modifierFlagsSel;
	private static boolean modifierFlagsBroken;

	private static int modifierGroup(int k) {
		for (int i = 0; i < MODIFIERS.length; i++) {
			if (MODIFIERS[i][0] == k || MODIFIERS[i][1] == k) {
				return i;
			}
		}
		return -1;
	}

	/** +[NSEvent modifierFlags]: the modifier keys held right now, whatever events this window saw; -1 when unavailable. */
	private static long modifierFlags() {
		if (modifierFlagsBroken) {
			return -1L;
		}
		try {
			if (nsEvent == 0L) {
				nsEvent = Objc.objc_getClass("NSEvent");
				modifierFlagsSel = Objc.sel_registerName("modifierFlags");
			}
			if (nsEvent == 0L || modifierFlagsSel == 0L) {
				modifierFlagsBroken = true;
				return -1L;
			}
			return Objc.objc_msgSend(nsEvent, modifierFlagsSel) & 0xFFFFFFFFL;
		} catch (Throwable t) {
			modifierFlagsBroken = true;
			return -1L;
		}
	}

	private static void release(int k) {
		if (down[k]) {
			down[k] = false;
			queue.add(new long[] {k, 0, 0, 0, System.nanoTime()});
		}
	}

	/** A click can be the first input after a modifier was released in another application. */
	static void releaseStaleModifiers() {
		boolean any = false;
		for (int[] pair : MODIFIERS) {
			any |= down[pair[0]] | down[pair[1]];
		}
		if (!any) {
			return;
		}
		long flags = modifierFlags();
		if (flags < 0L) {
			return;
		}
		for (int i = 0; i < MODIFIERS.length; i++) {
			if ((flags & MODIFIER_MASKS[i]) == 0L) {
				release(MODIFIERS[i][0]);
				release(MODIFIERS[i][1]);
			}
		}
	}

	static void focusLost() {
		freecamPress = false;
		// AppKit can send the key-up to the next window. Keep the event stream and polling in sync.
		for (int k = 0; k < down.length; k++) {
			release(k);
		}
	}

	public static void create() {
	}

	public static void destroy() {
	}

	public static boolean isCreated() {
		return Win.isCreated();
	}

	public static void poll() {
		Win.pump();
	}

	public static boolean next() {
		long[] e = queue.poll();
		if (e == null) {
			return false;
		}
		current = e;
		return true;
	}

	public static int getNumKeyboardEvents() {
		return queue.size();
	}

	public static int getEventKey() {
		return (int)current[0];
	}

	public static boolean getEventKeyState() {
		return current[1] != 0;
	}

	public static char getEventCharacter() {
		return (char)current[2];
	}

	public static boolean isRepeatEvent() {
		return current[3] != 0;
	}

	public static long getEventNanoseconds() {
		return current[4];
	}

	public static boolean isKeyDown(int key) {
		return key >= 0 && key < 256 && down[key];
	}

	public static void enableRepeatEvents(boolean enable) {
		repeat = enable;
	}

	public static boolean areRepeatEventsEnabled() {
		return repeat;
	}

	public static String getKeyName(int key) {
		return Keyboard.getKeyName(key); // pure Java table in LWJGL
	}

	public static int getKeyIndex(String name) {
		return Keyboard.getKeyIndex(name);
	}

	public static int getKeyCount() {
		return Keyboard.getKeyCount();
	}

	private Keys() {
	}
}
