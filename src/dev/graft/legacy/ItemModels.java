package dev.graft.legacy;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.IBakedModel;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumFacing;
import net.optifine.CustomColors;

/**
 * Keeps the finished vertices of item models. RenderItem puts every face of every item together again each frame (an
 * item drawn from a flat texture has 50 to 250 faces, each with a colour lookup); a wall of item frames is thousands of
 * faces. What comes out depends only on the model's face lists and the colours, so with both unchanged the vertices of
 * last time are added in one piece. The bridge agent calls this from RenderItem (graft.bridge.itemModels).
 */
public final class ItemModels {
	/** Bits of the flags the agent passes. */
	public static final int OFF = 1, CUSTOM_COLORS = 2;
	private static final int LISTS = 7, KINDS = 4, MAX_VERTICES = 4096, MAX_MISSES = 64;

	/** The vertices for one colouring. */
	private static final class Kind {
		int color;
		boolean tinted, custom;
		int[] tints; // what the item's colour lookup said for each of Entry.layers
		int[] data;
	}

	private static final class Entry {
		final List<?>[] lists = new List<?>[LISTS];
		final int[] sizes = new int[LISTS];
		int[] layers; // the different tint layers of its faces
		final Kind[] kinds = new Kind[KINDS];
		int next, misses;
	}

	private static final Map<IBakedModel, Entry> ENTRIES = new WeakHashMap<>();
	private static Thread owner;

	private static List<BakedQuad> list(IBakedModel model, int i) {
		return i < LISTS - 1 ? model.func_177551_a(EnumFacing.field_82609_l[i]) : model.func_177550_a();
	}

	/** A model may build its lists anew on each call: then nothing kept for it is valid. */
	private static boolean same(Entry e, IBakedModel model) {
		for (int i = 0; i < LISTS; i++) {
			List<BakedQuad> l = list(model, i);
			if (l != e.lists[i] || l.size() != e.sizes[i]) {
				return false;
			}
		}
		return true;
	}

	private static int tint(ItemStack stack, int layer, boolean custom) {
		int c = stack.func_77973_b().func_82790_a(stack, layer);
		return custom ? CustomColors.getColorFromItemStack(stack, layer, c) : c;
	}

	private static boolean usable(WorldRenderer out, int flags) {
		if ((flags & OFF) != 0 || out.func_178973_g().func_177338_f() != 28) {
			return false;
		}
		if (owner == null) {
			owner = Thread.currentThread();
		}
		return owner == Thread.currentThread();
	}

	/** Adds the kept vertices; false = there are none, the game puts the model together. */
	public static boolean add(WorldRenderer out, IBakedModel model, int color, ItemStack stack, int flags) {
		if (!usable(out, flags)) {
			return false;
		}
		Entry e = ENTRIES.get(model);
		if (e == null || e.misses >= MAX_MISSES || !same(e, model)) {
			return false;
		}
		boolean tinted = color == -1 && stack != null, custom = (flags & CUSTOM_COLORS) != 0;
		kinds:
		for (Kind k : e.kinds) {
			if (k == null || k.color != color || k.tinted != tinted || k.custom != custom) {
				continue;
			}
			if (tinted) {
				for (int i = 0; i < e.layers.length; i++) {
					if (tint(stack, e.layers[i], custom) != k.tints[i]) {
						continue kinds;
					}
				}
			}
			e.misses = 0;
			out.func_178981_a(k.data);
			return true;
		}
		return false;
	}

	/** The game has just put the model together: keep the result, the only thing in the buffer. */
	public static void keep(WorldRenderer out, IBakedModel model, int color, ItemStack stack, int flags) {
		int vertices = out.func_178989_h();
		if (vertices == 0 || vertices > MAX_VERTICES || !usable(out, flags)) {
			return;
		}
		Entry e = ENTRIES.get(model);
		if (e == null || e.misses < MAX_MISSES && !same(e, model)) {
			Entry n = new Entry();
			n.misses = e == null ? 0 : e.misses;
			int[] layers = new int[8];
			int count = 0;
			for (int i = 0; i < LISTS; i++) {
				List<BakedQuad> l = list(model, i);
				n.lists[i] = l;
				n.sizes[i] = l.size();
				faces:
				for (BakedQuad q : l) {
					if (q.func_178212_b()) {
						int layer = q.func_178211_c();
						for (int j = 0; j < count; j++) {
							if (layers[j] == layer) {
								continue faces;
							}
						}
						if (count == layers.length) {
							layers = Arrays.copyOf(layers, count * 2);
						}
						layers[count++] = layer;
					}
				}
			}
			n.layers = Arrays.copyOf(layers, count);
			ENTRIES.put(model, e = n);
		}
		if (e.misses >= MAX_MISSES || ++e.misses >= MAX_MISSES) { // changes every time: not worth the copies
			Arrays.fill(e.kinds, null);
			return;
		}
		Kind k = new Kind();
		k.color = color;
		k.tinted = color == -1 && stack != null;
		k.custom = (flags & CUSTOM_COLORS) != 0;
		if (k.tinted) {
			k.tints = new int[e.layers.length];
			for (int i = 0; i < k.tints.length; i++) {
				k.tints[i] = tint(stack, e.layers[i], k.custom);
			}
		}
		ByteBuffer b = out.func_178966_f().duplicate().order(out.func_178966_f().order());
		b.clear();
		IntBuffer ints = b.asIntBuffer();
		k.data = new int[vertices * 7];
		ints.get(k.data);
		e.kinds[e.next++ & KINDS - 1] = k;
	}

	private ItemModels() {
	}
}
