package dev.graft.legacy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.BlockPos;

/**
 * The block entities of a chunk section, as the list the game keeps them in, which also knows whether all of them are
 * out of render range. With a high render distance nearly all are, and asking each one takes two reads that miss the
 * CPU caches, twice per frame. The bridge agent (graft.bridge.tileLists) has CompiledChunk make these lists, has
 * TileEntity report changed positions, and asks from the block entity loop of RenderGlobal.
 */
public final class TileList extends ArrayList<TileEntity> {
	private static final long serialVersionUID = 1L;

	/** Goes up whenever some block entity's position changes. Any thread: the integrated server has its own. */
	private static final AtomicInteger MOVES = new AtomicInteger();

	/** Whether a class is the game's own with TileEntity's range; other classes may do what they like. */
	private static final ClassValue<Boolean> PLAIN = new ClassValue<Boolean>() {
		@Override
		protected Boolean computeValue(Class<?> type) {
			try {
				boolean plain = type.getMethod("func_145833_n").getDeclaringClass() == TileEntity.class
						&& type.getMethod("func_145835_a", double.class, double.class, double.class).getDeclaringClass() == TileEntity.class;
				for (Class<?> c = type; plain && c != TileEntity.class; c = c.getSuperclass()) {
					plain = c.getName().startsWith("net.minecraft.") && c.getClassLoader() == TileEntity.class.getClassLoader();
				}
				return plain;
			} catch (Throwable e) {
				return false;
			}
		}
	};

	/** Whether the agent has TileEntity report its moves. */
	private static final boolean REPORTED = reported();

	private static boolean reported() {
		try {
			TileEntity.class.getDeclaredField("graft$listsOff");
			return true;
		} catch (Throwable e) {
			return false;
		}
	}

	private int listed = -1, moves; // modCount and MOVES when the box was made
	private boolean plain;
	private double range;
	private int minX, minY, minZ, maxX, maxY, maxZ;

	/** Some block entity is somewhere else now. */
	public static void moved() {
		MOVES.incrementAndGet();
	}

	/** Whether each block entity of the list would fail the renderer's own check: distance squared < range. */
	public static boolean outOfRange(List<?> list, double x, double y, double z) {
		return list instanceof TileList && ((TileList)list).out(x, y, z);
	}

	private boolean out(double x, double y, double z) {
		int now = MOVES.get();
		if (listed != modCount || moves != now) {
			measure();
			listed = modCount;
			moves = now;
		}
		if (!plain) {
			return false;
		}
		// The nearest a member can be, by the same steps as TileEntity.func_145835_a: each rounds in the same direction
		// for a larger distance, so no member's result is smaller. A NaN gives 0 or NaN: not out of range.
		double dx = gap(minX, maxX, x), dy = gap(minY, maxY, y), dz = gap(minZ, maxZ, z);
		return dx * dx + dy * dy + dz * dz >= range;
	}

	private static double gap(int min, int max, double at) {
		double d = min + 0.5 - at;
		if (d > 0) {
			return d;
		}
		d = max + 0.5 - at;
		return d < 0 ? d : 0;
	}

	private void measure() {
		plain = false;
		if (!REPORTED) {
			return;
		}
		minX = minY = minZ = Integer.MAX_VALUE;
		maxX = maxY = maxZ = Integer.MIN_VALUE;
		range = 0;
		for (int i = 0, n = size(); i < n; i++) {
			TileEntity t = get(i);
			BlockPos p = t == null || !PLAIN.get(t.getClass()) ? null : t.func_174877_v();
			if (p == null || p.getClass() != BlockPos.class) { // a mutable position moves without a word
				return;
			}
			int x = p.func_177958_n(), y = p.func_177956_o(), z = p.func_177952_p();
			minX = Math.min(minX, x);
			minY = Math.min(minY, y);
			minZ = Math.min(minZ, z);
			maxX = Math.max(maxX, x);
			maxY = Math.max(maxY, y);
			maxZ = Math.max(maxZ, z);
			range = Math.max(range, t.func_145833_n());
		}
		plain = !isEmpty();
	}

	@Override
	public TileEntity set(int index, TileEntity tile) {
		modCount++; // the only change ArrayList does not count
		return super.set(index, tile);
	}
}
