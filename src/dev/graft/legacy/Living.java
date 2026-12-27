package dev.graft.legacy;

import com.moonsworth.lunar.lib.adventure.text.Component;
import com.moonsworth.lunar.lib.adventure.text.TextComponent;
import java.util.List;

/**
 * What the renderer of living entities asks for again and again although the answer is known. The bridge agent calls
 * this from RendererLivingEntity (graft.bridge.layerLight and graft.bridge.tagText).
 */
public final class Living {
	private static final int SIZE = 1024; // a power of two; a busy lobby has about 200 lines of text above heads
	private static final String TEXT = "com.moonsworth.lunar.lib.adventure.text.TextComponentImpl";

	/** What was asked last for a text, and the answer. Texts are never changed, only replaced. */
	private static final class Asked {
		Object text;
		String name;
		boolean contains;
	}

	private static final Asked[] ASKED = new Asked[SIZE];
	private static Class<?> plain; // the one class of text whose content is all in itself and its children
	private static Thread owner;

	private Living() {
	}

	/** Whether this renderer has its own overlay colour (the creeper about to explode), which may depend on the light. */
	public static boolean usesLight(Class<?> renderer, Class<?> base, String method) {
		try {
			for (Class<?> c = renderer; c != base; c = c.getSuperclass()) {
				for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
					if (m.getName().equals(method)) {
						return true;
					}
				}
			}
			return false;
		} catch (Throwable unknown) {
			return true;
		}
	}

	private static int slot(Object text) {
		int h = System.identityHashCode(text);
		return (h ^ h >>> 10) & SIZE - 1;
	}

	private static boolean here() {
		if (owner == null) {
			owner = Thread.currentThread();
		}
		return owner == Thread.currentThread();
	}

	/** Whether the text contains the name, as kept: 0 no, 1 yes, -1 not known. */
	public static int contains(Object text, String[] names) {
		if (names.length != 1 || !here()) {
			return -1;
		}
		Asked a = ASKED[slot(text)];
		return a == null || a.text != text || a.name != names[0] && !names[0].equals(a.name) ? -1 : a.contains ? 1 : 0;
	}

	public static void keep(Object text, String[] names, boolean contains) {
		if (names.length != 1 || names[0] == null || !here() || !plain(text)) {
			return;
		}
		int i = slot(text);
		Asked a = ASKED[i];
		if (a == null) {
			a = ASKED[i] = new Asked();
		}
		a.text = text;
		a.name = names[0];
		a.contains = contains;
	}

	/** Other kinds of text (translated ones, Minecraft's own wrapped) can say something else the next time. */
	private static boolean plain(Object text) {
		if (!(text instanceof TextComponent)) {
			return false;
		}
		Class<?> c = text.getClass();
		if (c != plain) {
			if (!TEXT.equals(c.getName())) {
				return false;
			}
			plain = c;
		}
		List<Component> children = ((Component)text).children();
		for (int i = 0; i < children.size(); i++) {
			if (!plain(children.get(i))) {
				return false;
			}
		}
		return true;
	}
}
