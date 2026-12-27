package dev.graft.legacy;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import dev.graft.legacy.shaders.ShaderPipeline;
import dev.graft.legacy.shaders.TerrainFormat;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ChunkRenderContainer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumWorldBlockLayer;

/**
 * Chunk layers in native vertex buffers: upload, delete and the draw of a layer's visible chunks (hooked from
 * ChunkRenderDispatcher, RenderChunk and VboRenderList). Render thread only, except upload.
 */
public final class Terrain {
	private static final int LAYERS = EnumWorldBlockLayer.values().length;

	/** One layer of a chunk: all that a draw needs, in one cache line. */
	private static final class Layer {
		long buf; // see MGL.newBuffer; 0 = nothing to draw
		int count, stride;
		boolean deleted; // the chunk is gone, but seen may still name this
	}

	private static final IdentityHashMap<RenderChunk, Layer[]> chunkLayers = new IdentityHashMap<RenderChunk, Layer[]>();

	/**
	 * lunar-cpu: the chunks of the last draw of a layer, in order, and what they have. The list stays nearly the same from
	 * frame to frame, and asking the map (three of them, before) for each of ~790 chunk layers was 3.6% of the render
	 * thread, all of it cache misses. render() walks this list along with the new one and asks the map for the rest.
	 */
	private static final class Seen {
		RenderChunk[] chunk = new RenderChunk[256];
		Layer[] layer = new Layer[256];
		int n;
	}

	private static final Seen[] seen = new Seen[LAYERS];
	private static Seen spare = new Seen();
	private static final int AHEAD = 6; // how far a chunk is searched for: that many may leave the list at one place

	static {
		for (int i = 0; i < LAYERS; i++) {
			seen[i] = new Seen();
		}
	}

	private static final Field CHUNKS = field("renderChunks", "field_178009_a"), INITIALIZED = field("initialized", "field_178007_b"),
		VX = field("viewEntityX", "field_178008_c"), VY = field("viewEntityY", "field_178005_d"), VZ = field("viewEntityZ", "field_178006_e");
	private static long[] drawBufs = new long[256];
	private static int[] drawCounts = new int[256];
	private static float[] drawOffs = new float[1024];
	private static final ThreadLocal<ByteBuffer> scratch = new ThreadLocal<ByteBuffer>();

	private Terrain() {
	}

	private static Field field(String dev, String srg) {
		for (String name : new String[] {dev, srg}) {
			try {
				Field f = ChunkRenderContainer.class.getDeclaredField(name);
				f.setAccessible(true);
				return f;
			} catch (NoSuchFieldException e) {
				// the other name
			}
		}
		throw new IllegalStateException("Graft: ChunkRenderContainer." + dev + " not found");
	}

	/** Stores a compiled layer; from a chunk worker as a task of the render thread. */
	public static ListenableFuture<Object> upload(final EnumWorldBlockLayer layer, final WorldRenderer wr, final RenderChunk chunk, CompiledChunk compiled) {
		Minecraft mc = Minecraft.func_71410_x();
		final int n = wr.func_178989_h();
		final long ext = ShaderPipeline.extendedTerrain && n > 0 && wr.func_178973_g().func_177338_f() == 28 ? extend(wr, n) : 0L;
		if (mc.func_152345_ab()) {
			store(layer, wr, chunk, ext, n);
			return Futures.immediateFuture(null);
		}
		final SettableFuture<Object> done = SettableFuture.create();
		mc.func_152344_a(new Runnable() {
			public void run() {
				if (!done.isCancelled()) {
					store(layer, wr, chunk, ext, n);
					done.set(null);
				} else {
					MGL.releaseBuffer(ext);
				}
			}
		});
		return done;
	}

	/** The 56-byte vertices shader packs read, made on the chunk worker. */
	private static long extend(WorldRenderer wr, int n) {
		ByteBuffer dst = scratch.get();
		if (dst == null || dst.capacity() < n * 56) {
			dst = ByteBuffer.allocateDirect(Math.max(n * 56, 1 << 20)).order(ByteOrder.nativeOrder());
			scratch.set(dst);
		}
		TerrainFormat.extend(wr.func_178966_f(), dst, n);
		return MGL.newBufferAnyThread(dst, n * 56L);
	}

	private static void store(EnumWorldBlockLayer layer, WorldRenderer wr, RenderChunk chunk, long ext, int extCount) {
		Layer[] of = chunkLayers.get(chunk);
		if (of == null) {
			chunkLayers.put(chunk, of = new Layer[LAYERS]);
			for (int i = 0; i < LAYERS; i++) {
				of[i] = new Layer();
			}
		}
		Layer l = of[layer.ordinal()];
		MGL.releaseBuffer(l.buf);
		l.buf = 0L;
		l.count = 0;
		if (ext != 0L) {
			l.buf = ext;
			l.count = extCount;
			l.stride = 56;
			return;
		}
		int n = wr.func_178989_h();
		if (n == 0) {
			return;
		}
		int size = wr.func_178973_g().func_177338_f();
		if (size != 28 && size != 56) {
			MGL.LOG.warn("Graft: unexpected chunk vertex format {}", new Object[] {wr.func_178973_g()});
			return;
		}
		l.buf = MGL.newBuffer(wr.func_178966_f(), (long)n * size);
		l.count = n;
		l.stride = size;
	}

	public static void delete(RenderChunk chunk) {
		Layer[] of = chunkLayers.remove(chunk);
		if (of != null) {
			for (Layer l : of) {
				l.deleted = true;
				MGL.releaseBuffer(l.buf);
			}
			if (chunkLayers.isEmpty()) { // the world is gone: keep nothing of it
				for (int i = 0; i < LAYERS; i++) {
					seen[i] = new Seen();
				}
			}
		}
	}

	private static void room(int n) {
		if (drawBufs.length < n) {
			drawBufs = new long[n];
			drawCounts = new int[n];
			drawOffs = new float[n * 4];
		}
	}

	/** Draws the layer for the chunks in the container, at their camera-relative places. */
	@SuppressWarnings("unchecked")
	public static void render(ChunkRenderContainer container, EnumWorldBlockLayer layer) {
		try {
			if (!INITIALIZED.getBoolean(container)) {
				return;
			}
			List<RenderChunk> chunks = (List<RenderChunk>)CHUNKS.get(container);
			double vx = VX.getDouble(container), vy = VY.getDouble(container), vz = VZ.getDouble(container);
			int li = layer.ordinal(), size = chunks.size(), n = 0, stride = 0, at = 0;
			room(size);
			Seen last = seen[li], now = spare;
			if (now.chunk.length < size) {
				now.chunk = new RenderChunk[size + size / 2];
				now.layer = new Layer[size + size / 2];
			}
			for (int i = 0; i < size; i++) {
				RenderChunk chunk = chunks.get(i);
				Layer l = null;
				for (int j = at, end = Math.min(last.n, at + AHEAD); j < end; j++) {
					if (last.chunk[j] == chunk) {
						l = last.layer[j];
						at = j + 1;
						break;
					}
				}
				if (l == null || l.deleted) {
					Layer[] of = chunkLayers.get(chunk);
					l = of == null ? null : of[li];
				}
				now.chunk[i] = chunk;
				now.layer[i] = l;
				if (l == null || l.buf == 0L) {
					continue;
				}
				if (stride == 0) {
					stride = l.stride;
				} else if (l.stride != stride) {
					continue;
				}
				BlockPos p = chunk.func_178568_j();
				drawBufs[n] = l.buf;
				drawCounts[n] = l.count;
				drawOffs[n * 4] = (float)(p.func_177958_n() - vx);
				drawOffs[n * 4 + 1] = (float)(p.func_177956_o() - vy);
				drawOffs[n * 4 + 2] = (float)(p.func_177952_p() - vz);
				n++;
			}
			now.n = size;
			seen[li] = now;
			spare = last;
			Arrays.fill(last.chunk, 0, last.n, null); // no chunk of an old world is kept
			Arrays.fill(last.layer, 0, last.n, null);
			last.n = 0;
			MGL.drawTerrain(drawBufs, drawCounts, drawOffs, n, stride);
			chunks.clear();
			GlStateManager.func_179117_G();
		} catch (IllegalAccessException e) {
			throw new IllegalStateException(e);
		}
	}

	/** The shadow pass of a shader pack: every chunk in the light's view, around the camera at (cx, cy, cz). */
	public static void drawShadow(double cx, double cy, double cz, boolean translucent) {
		room(chunkLayers.size());
		for (int li = translucent ? 3 : 0; li < (translucent ? 4 : 3); li++) {
			int n = 0, stride = 0;
			for (Map.Entry<RenderChunk, Layer[]> e : chunkLayers.entrySet()) {
				Layer l = e.getValue()[li];
				if (l.buf == 0L) {
					continue;
				}
				if (stride == 0) {
					stride = l.stride;
				} else if (l.stride != stride) {
					continue;
				}
				BlockPos p = e.getKey().func_178568_j();
				double rx = p.func_177958_n() - cx, ry = p.func_177956_o() - cy, rz = p.func_177952_p() - cz;
				if (!ShaderPipeline.inShadowView(rx + 8.0, ry + 8.0, rz + 8.0)) {
					continue;
				}
				drawBufs[n] = l.buf;
				drawCounts[n] = l.count;
				drawOffs[n * 4] = (float)rx;
				drawOffs[n * 4 + 1] = (float)ry;
				drawOffs[n * 4 + 2] = (float)rz;
				n++;
			}
			MGL.drawTerrain(drawBufs, drawCounts, drawOffs, n, stride);
		}
	}
}
