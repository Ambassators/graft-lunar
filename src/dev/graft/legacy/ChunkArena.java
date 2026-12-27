package dev.graft.legacy;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * lunar-terrain: vertex memory of chunk layers, cut out of a few large MTLBuffers, so that the ~2700 chunk draws of a frame
 * need a buffer bind only where the arena changes (starr/src/graftfast.m, drawChunks). A block is named by a negative long (Metal
 * object pointers are positive): bit 63 | size in units << 36 | arena << 20 | offset in units. A unit is 112 bytes, four
 * 28-byte or two 56-byte vertices, so a block always starts at a whole vertex of either layout.
 *
 * Blocks are reserved by chunk workers and by the render thread. A released block may still be read by frames the GPU has
 * not finished: it stays reserved until the frame it was released in has completed ({@link #completed}).
 *
 * -Dgraft.terrain: arena; native = one MTLBuffer per chunk layer, drawn in one native call; java = the old loop.
 */
final class ChunkArena {
	static final int JAVA = 0, NATIVE = 1, ARENA = 2;
	static final int MODE = mode();

	static final int UNIT = 112;
	private static final int UNITS = (32 << 20) / UNIT, ROUND = 4, MAX_ARENAS = 1 << 16;

	/** MTLBuffer of each arena, 0 = unused slot; replaced, never resized, so the render thread can read it without the lock. */
	static volatile long[] buffers = new long[0];
	private static long[] contents = new long[0];
	@SuppressWarnings({"unchecked", "rawtypes"})
	private static TreeMap<Integer, Integer>[] free = new TreeMap[0]; // per arena: offset -> size of each free block
	private static final TreeSet<Long> bySize = new TreeSet<Long>(); // the same blocks as size << 36 | arena << 20 | offset
	private static int empty; // arenas without a reserved block

	private static final class Pending {
		long[] blocks = new long[64];
		int n;
	}

	private static final Pending[] pending = {new Pending(), new Pending(), new Pending(), new Pending()}; // by MGL frame slot

	private ChunkArena() {
	}

	private static int mode() {
		String s = System.getProperty("graft.terrain", "arena");
		int m = "java".equals(s) ? JAVA : "native".equals(s) ? NATIVE : ARENA;
		if (m != JAVA) {
			try {
				Objc.drawChunks(0L, null, null, null, 0, 0L, null, 0L, 0, false);
			} catch (LinkageError e) { // an older metalbridge.dylib
				MGL.LOG.warn("Graft: no native drawChunks, chunks are drawn one JNI call at a time");
				m = JAVA;
			}
		}
		return m;
	}

	private static long key(int arena, int off, int size) {
		return (long)size << 36 | (long)arena << 20 | off;
	}

	/** Copies len bytes at src into a block; 0 if it does not fit in an arena or there is no memory for another one. Any thread. */
	static long store(long device, long src, long len) {
		long units = (len + UNIT - 1) / UNIT;
		units = (units + ROUND - 1) / ROUND * ROUND;
		if (len <= 0 || units > UNITS / 4) {
			return 0L;
		}
		long block, dst;
		synchronized (ChunkArena.class) {
			block = reserve(device, (int)units);
			if (block == 0L) {
				return 0L;
			}
			dst = contents[(int)(block >> 20) & 0xFFFF] + (block & 0xFFFFF) * UNIT;
		}
		Objc.memcpy(dst, src, len);
		return block;
	}

	private static long reserve(long device, int units) {
		Long k = bySize.ceiling((long)units << 36);
		if (k == null) {
			if (!grow(device)) {
				return 0L;
			}
			k = bySize.ceiling((long)units << 36);
		}
		int size = (int)(k >> 36), arena = (int)(k >> 20) & 0xFFFF, off = (int)(k & 0xFFFFF);
		bySize.remove(k);
		free[arena].remove(off);
		if (size == UNITS) {
			empty--;
		}
		if (size > units) {
			free[arena].put(off + units, size - units);
			bySize.add(key(arena, off + units, size - units));
		}
		return Long.MIN_VALUE | key(arena, off, units);
	}

	private static boolean grow(long device) {
		int i = 0;
		while (i < buffers.length && buffers[i] != 0L) {
			i++;
		}
		if (i == MAX_ARENAS) {
			return false;
		}
		long buf = Objc.objc_msgSend(device, Objc.sel("newBufferWithLength:options:"), (long)UNITS * UNIT, 0L);
		if (buf == 0L) {
			return false;
		}
		long[] b = java.util.Arrays.copyOf(buffers, Math.max(buffers.length, i + 1));
		contents = java.util.Arrays.copyOf(contents, b.length);
		free = java.util.Arrays.copyOf(free, b.length);
		b[i] = buf;
		contents[i] = Objc.send(buf, "contents");
		free[i] = new TreeMap<Integer, Integer>();
		free[i].put(0, UNITS);
		bySize.add(key(i, 0, UNITS));
		empty++;
		buffers = b;
		return true;
	}

	/** The block is not drawn any more by draws recorded from now on; frame = MGL's current frame slot. */
	static synchronized void release(long block, int frame) {
		Pending p = pending[frame];
		if (p.n == p.blocks.length) {
			p.blocks = java.util.Arrays.copyOf(p.blocks, p.n * 2);
		}
		p.blocks[p.n++] = block;
	}

	/** The GPU has finished every frame up to and including the last one recorded in this frame slot. */
	static void completed(int frame) {
		if (pending[frame].n == 0) { // only the render thread releases
			return;
		}
		synchronized (ChunkArena.class) {
			Pending p = pending[frame];
			for (int i = 0; i < p.n; i++) {
				reclaim(p.blocks[i]);
			}
			p.n = 0;
		}
	}

	private static void reclaim(long block) {
		int size = (int)((block & Long.MAX_VALUE) >> 36), arena = (int)(block >> 20) & 0xFFFF, off = (int)(block & 0xFFFFF);
		TreeMap<Integer, Integer> f = free[arena];
		Map.Entry<Integer, Integer> before = f.lowerEntry(off), after = f.higherEntry(off);
		if (after != null && after.getKey() == off + size) {
			f.remove(after.getKey());
			bySize.remove(key(arena, after.getKey(), after.getValue()));
			size += after.getValue();
		}
		if (before != null && before.getKey() + before.getValue() == off) {
			bySize.remove(key(arena, before.getKey(), before.getValue()));
			off = before.getKey();
			size += before.getValue();
		}
		if (size == UNITS && empty > 0) { // one empty arena is kept for the next chunks
			f.clear();
			free[arena] = null;
			long[] b = buffers.clone();
			long buf = b[arena];
			b[arena] = contents[arena] = 0L;
			buffers = b;
			Objc.send(buf, "release");
			return;
		}
		if (size == UNITS) {
			empty++;
		}
		f.put(off, size);
		bySize.add(key(arena, off, size));
	}

	/** Test: {arenas, free blocks, free units, blocks waiting for the GPU}; throws if the free lists contradict each other. */
	static synchronized int[] check() {
		int arenas = 0, blocks = 0, units = 0, whole = 0;
		for (int a = 0; a < buffers.length; a++) {
			if (buffers[a] == 0L) {
				continue;
			}
			arenas++;
			int end = -1;
			for (Map.Entry<Integer, Integer> e : free[a].entrySet()) {
				if (e.getKey() <= end || e.getKey() + e.getValue() > UNITS || !bySize.contains(key(a, e.getKey(), e.getValue()))) {
					throw new IllegalStateException("arena " + a + " free list");
				}
				end = e.getKey() + e.getValue();
				blocks++;
				units += e.getValue();
				whole += e.getValue() == UNITS ? 1 : 0;
			}
		}
		if (blocks != bySize.size() || whole != empty) {
			throw new IllegalStateException("free lists differ: " + blocks + "/" + bySize.size() + ", empty " + whole + "/" + empty);
		}
		return new int[] {arenas, blocks, units, pending[0].n + pending[1].n + pending[2].n + pending[3].n};
	}
}
