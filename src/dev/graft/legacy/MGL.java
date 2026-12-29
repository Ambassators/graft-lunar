package dev.graft.legacy;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;

import static dev.graft.legacy.Objc.*;

/**
 * OpenGL 1.x/2.x (the subset Minecraft 1.8.9 and Forge use) implemented on Metal. {@link GlTransformer} points every
 * matching org.lwjgl.opengl call here (same name and descriptor). Render targets keep GL's bottom-up row order (the vertex
 * shader flips y), so texture uploads, read-backs and viewports use GL coordinates unchanged; present() flips once.
 * Single-threaded, like the GL context it replaces.
 */
public final class MGL {
	static final Logger LOG = LogManager.getLogger("Graft");

	// ---------------------------------------------------------------- Metal objects

	private static final int BGRA8 = 80, DEPTH32F = 252;
	private static final long S_RENDER_PIPELINE = sel("setRenderPipelineState:"), S_DEPTH_STATE = sel("setDepthStencilState:"),
		S_VBYTES = sel("setVertexBytes:length:atIndex:"), S_FBYTES = sel("setFragmentBytes:length:atIndex:"),
		S_VBUF = sel("setVertexBuffer:offset:atIndex:"), S_FTEX = sel("setFragmentTexture:atIndex:"),
		S_FSAMP = sel("setFragmentSamplerState:atIndex:"), S_DRAW = sel("drawPrimitives:vertexStart:vertexCount:"),
		S_DRAW_IDX = sel("drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferOffset:"), S_CULL = sel("setCullMode:"),
		S_BIAS = sel("setDepthBias:slopeScale:clamp:");

	static final long device; // lunar-glass: this and the methods below that are not private are used by Glass
	private static final long queue, vfn, tvfn, ffn, presentPipe, white, fixedLib, clearVfn;
	private static long cmd, renc, benc, pool;
	private static Thread poolThread; // a pool can only be ended by the thread that began it
	private static int encFb = -1, encW, encH;
	private static boolean encDepth;

	private static long library() {
		return library("fixed.metal");
	}

	/** Compiles a packaged shader source. */
	static long library(String name) {
		String src;
		try (InputStream in = MGL.class.getResourceAsStream("/assets/graft/" + name)) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] b = new byte[8192];
			for (int n; (n = in.read(b)) > 0; ) {
				out.write(b, 0, n);
			}
			src = new String(out.toByteArray(), "UTF-8");
		} catch (Exception e) {
			throw new IllegalStateException("Graft: missing " + name, e);
		}
		ByteBuffer err = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
		long lib = objc_msgSend(device, sel("newLibraryWithSource:options:error:"), nsString(src), 0L, Objc.address(err));
		if (lib == 0L) {
			throw new IllegalStateException("Graft: shader compile failed: " + string(send(err.getLong(0), "localizedDescription")));
		}
		return lib;
	}

	static long attachment(long desc) {
		return send(send(desc, "colorAttachments"), "objectAtIndexedSubscript:", 0L);
	}

	static long newPipeline(long desc) {
		ByteBuffer err = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
		boolean background = Thread.currentThread() == specThread; // lunar-gpu: see specialised()
		long archives = background ? 0L : archiveArray;
		if (archives != 0L) {
			send(desc, "setBinaryArchives:", archives); // compiled on an earlier run: no compile now
		}
		long ftP0 = System.nanoTime(); // lunar-perf: pipeline builds counted and timed for the frame-time recorder
		long p = objc_msgSend(device, sel("newRenderPipelineStateWithDescriptor:error:"), desc, Objc.address(err));
		if (!background) {
			ftPipeNanos += System.nanoTime() - ftP0; // lunar-perf (loader-thread prewarm builds may race this: diagnostics only)
			ftPipes++; // lunar-perf
		}
		if (p != 0L && archives != 0L) {
			synchronized (ARCHIVE_LOCK) {
				if ((objc_msgSend(archive, sel("addRenderPipelineFunctionsWithDescriptor:error:"), desc, Objc.address(err)) & 0xFF) != 0L) { // BOOL
					archiveDirty = true;
					archiveAdded = System.nanoTime();
				}
			}
		}
		send(desc, "release");
		if (p == 0L) {
			LOG.error("Graft: pipeline failed: {}", string(send(err.getLong(0), "localizedDescription")));
		}
		return p;
	}

	// ---------------------------------------------------------------- pipeline binary archive (graft/shadercache)

	private static final Object ARCHIVE_LOCK = new Object();
	private static volatile long archive, archiveArray;
	private static java.io.File archiveFile;
	private static volatile boolean archiveDirty;
	private static volatile long archiveAdded;

	/**
	 * Opens the MTLBinaryArchive kept at this file (or starts an empty one): pipeline states found there are not compiled
	 * again, so a pack's second launch has no pipeline-compile hitches. -Dgraft.pipelineArchive=false turns it off.
	 */
	public static void openPipelineArchive(java.io.File f) {
		if (archive != 0L || "false".equals(System.getProperty("graft.pipelineArchive"))) {
			return;
		}
		try {
			long desc = send(send(cls("MTLBinaryArchiveDescriptor"), "alloc"), "init");
			ByteBuffer err = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
			long a = 0L;
			if (f.isFile()) {
				send(desc, "setUrl:", send(cls("NSURL"), "fileURLWithPath:", nsString(f.getAbsolutePath())));
				a = objc_msgSend(device, sel("newBinaryArchiveWithDescriptor:error:"), desc, Objc.address(err));
				if (a == 0L) { // made by another OS / GPU driver: start over
					LOG.info("Graft: pipeline archive {} not usable, starting a new one", f);
					send(desc, "setUrl:", 0L);
				}
			}
			if (a == 0L) {
				a = objc_msgSend(device, sel("newBinaryArchiveWithDescriptor:error:"), desc, Objc.address(err));
			}
			send(desc, "release");
			if (a != 0L) {
				archiveFile = f;
				archive = a;
				archiveArray = send(send(cls("NSArray"), "arrayWithObject:", a), "retain");
			}
		} catch (RuntimeException e) {
			LOG.warn("Graft: no pipeline archive: {}", e.toString());
		}
	}

	/** Writes the archive when new pipelines were added and none for a few seconds (a write is a few ms; rare). */
	public static void savePipelineArchive(boolean now) {
		if (!archiveDirty || !now && System.nanoTime() - archiveAdded < 5_000_000_000L) {
			return;
		}
		synchronized (ARCHIVE_LOCK) {
			archiveDirty = false;
			java.io.File tmp = new java.io.File(archiveFile.getPath() + ".tmp");
			archiveFile.getParentFile().mkdirs();
			ByteBuffer err = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
			long url = send(cls("NSURL"), "fileURLWithPath:", nsString(tmp.getAbsolutePath()));
			if ((objc_msgSend(archive, sel("serializeToURL:error:"), url, Objc.address(err)) & 0xFF) != 0L) { // BOOL
				if (!tmp.renameTo(archiveFile)) {
					tmp.delete();
				}
			} else {
				LOG.warn("Graft: could not save the pipeline archive: {}", string(send(err.getLong(0), "localizedDescription")));
			}
		}
	}

	static long newTexture(int w, int h, int levels, int format) {
		long d = objc_msgSend(cls("MTLTextureDescriptor"), sel("texture2DDescriptorWithPixelFormat:width:height:mipmapped:"), format, w, h, 0L);
		send(d, "setMipmapLevelCount:", levels);
		send(d, "setUsage:", 1L | 4L); // shader read | render target
		send(d, "setStorageMode:", 2L); // private
		return send(device, "newTextureWithDescriptor:", d);
	}

	/** The open command buffer, for anything but a render pass of beginPass. */
	static long cmd() {
		if (heldOld) {
			sendHeld();
		}
		passCmd();
		cmdOther = true;
		return cmd;
	}

	private static long passCmd() {
		if (cmd == 0L) {
			cmd = send(send(queue, "commandBuffer"), "retain");
			cmdOther = false;
			cmdColor = cmdDepth = 0L;
		}
		return cmd;
	}

	// ---------------------------------------------------------------- frames nobody sees (lunar-unseen)

	// Without a limit the game makes several frames per refresh and the display takes one: at 412 fps on a 120 Hz panel seven
	// frames in ten were drawn in full by the GPU and never shown. Which frame is shown is known when it ends (presentDue),
	// and until then nothing of it has to be on the GPU. So a frame that is not shown is recorded as always, but its command
	// buffers are held back; when the next frame clears what they drew into, they are thrown away. Everything else that
	// happens first (that picture read or drawn on without a clear, an upload, a copy, a shader program) commits them, in
	// their order, as if they had never been held. Only command buffers made of nothing but passes into one framebuffer
	// are held: a frame with an upload in it goes to the GPU. The HUD's (see park) are held from the start, because
	// they are ready before the frame's end. Needs the present thread and no frameBlend, which mixes in every frame.
	// skipUnseen in config/graft.properties, -Dgraft.skipUnseen.
	static boolean skipOn = !"false".equals(System.getProperty("graft.skipUnseen"));
	private static boolean skipNow; // for the frame being recorded
	private static final int HELD = 8;
	private static final long[] heldCb = new long[HELD], heldCbColor = new long[HELD], heldCbDepth = new long[HELD]; // in GL's order
	private static int heldCbs, heldSlot; // whose transient memory they use
	private static boolean heldOld, heldLast; // they are an earlier frame's; its last one is still there
	private static boolean cmdOther; // the open command buffer has more in it than passes into cmdColor and cmdDepth
	private static long cmdColor, cmdDepth;
	static int ftUnseen, ftUnseenSent; // frames thrown away; held command buffers that were needed after all

	private static void hold(long cb, long color, long depth) {
		heldCb[heldCbs] = cb;
		heldCbColor[heldCbs] = color;
		heldCbDepth[heldCbs++] = depth;
		heldSlot = frame;
	}

	private static void sendHeld() {
		for (int i = 0; i < heldCbs; i++) {
			send(heldCb[i], "commit");
			partCmd[heldSlot][partN[heldSlot]++] = heldCb[i];
		}
		if (heldOld) {
			ftUnseenSent += heldCbs;
		}
		heldCbs = 0;
		heldOld = heldLast = false;
	}

	/** A pass is about to begin: the last held command buffer is not needed if this clears what it drew, all others are. */
	private static void passOver(long color, long depth, boolean cleared) {
		int i = heldCbs - 1;
		if (cleared && encColors == 1 && heldCbColor[i] == color && heldCbDepth[i] == depth) {
			send(heldCb[i], "release");
			heldCbs = i;
			heldOld = i > 0;
			if (heldLast) {
				ftUnseen++;
				heldLast = false;
			}
			return;
		}
		sendHeld();
	}

	/** This texture is about to be read. */
	private static void readsHeld(long mtl) {
		for (int i = 0; i < heldCbs; i++) {
			if (heldCbColor[i] == mtl || heldCbDepth[i] == mtl) {
				sendHeld();
				return;
			}
		}
	}

	/** True if the GPU may still be working on what was recorded in this frame slot. */
	private static boolean busy(int slot) {
		return frameCmd[slot] != 0L || partN[slot] > 0;
	}

	/** The busy slot recorded first, or -1. */
	private static int oldest() {
		int o = -1;
		for (int i = 0; i < FRAMES; i++) {
			if (busy(i) && (o < 0 || frameSeq[i] < frameSeq[o])) {
				o = i;
			}
		}
		return o;
	}

	/** After a frame: waits until the GPU is less than `frames` frames behind, and picks the slot for the next one. */
	private static void nextSlot() {
		frameSeq[frame] = frameNumber;
		int n = 0;
		for (int i = 0; i < FRAMES; i++) {
			n += busy(i) ? 1 : 0;
		}
		for (; n >= frames; n--) {
			retire(oldest());
		}
		int next = 0;
		while (next < FRAMES && (busy(next) || heldCbs > 0 && next == heldSlot)) {
			next++;
		}
		if (next == FRAMES) {
			retire(next = oldest());
		}
		frame = next;
		int first = oldest();
		if (first < 0 || frameSeq[first] > frameSeq[frame]) {
			ChunkArena.completed(frame); // lunar-terrain: not while an earlier frame may still read what was released in this slot
		}
	}

	/** Ends every open pass, also one set aside. */
	static void endEncoders() {
		endPass();
		unpark();
	}

	private static void endPass() {
		if (heldFb != 0) {
			applyClear(heldFb); // starts (and below ends) the pass that clears it
		}
		if (renc != 0L) {
			flushBatch(); // lunar-cpu: a draw still waiting for more quads belongs to this encoder
			send(renc, "endEncoding");
			renc = 0L;
			encFb = -1;
			if (DUMP_FRAME >= 0 && (frameNumber == DUMP_FRAME || frameNumber == DUMP_FRAME + 1)) {
				LOG.info("Graft: frame {} pass {} fb {} prog {} colors {} fmt {}", frameNumber, dumpIndex, lastPassFb,
					Programs.current != null ? Programs.current.id : 0, encColors, java.util.Arrays.toString(java.util.Arrays.copyOf(encFormats, encColors)));
				if (frameNumber == DUMP_FRAME + 1) {
					dumpPass();
				} else {
					dumpIndex++;
				}
			}
		}
		if (benc != 0L) {
			send(benc, "endEncoding");
			benc = 0L;
		}
	}

	// ---------------------------------------------------------------- a pass set aside (lunar-park)

	// Lunar draws its HUD into a framebuffer of its own in the middle of the frame and then goes on in the game's. The game's
	// pass was ended for that and a second one started, which wrote the whole picture to memory and read it back. Now the
	// open pass is set aside and the other framebuffer gets a command buffer of its own that is committed first; back in the
	// game's framebuffer the same pass goes on. That changes the order in which the GPU works, so only when neither pass can
	// tell (canPark): then the other pass's results are there before the parked pass goes on to read them. Everything that
	// does not fit (an upload, a read-back, a third framebuffer, a texture the parked pass drew) ends the parked pass and
	// commits it first, which is GL's order again. Its command buffer has to hold nothing before the pass, or that would
	// move behind the other pass too.
	private static final boolean PARK = !"false".equals(System.getProperty("graft.parkPass"));
	private static long parkCmd, parkEnc, parkColor, parkDepth; // the pass set aside; parkEnc 0 = none
	private static int parkFb, parkPass, passes, passId, soloPass = -1, progPass = -1; // passId: number of the open pass; a resumed one keeps it
	private static final long[][] partCmd = new long[4][8 + HELD]; // command buffers of a frame committed before its last
	private static final int[] partN = new int[4];

	/** True if a pass on this framebuffer may run on the GPU before the open or parked pass of the current command buffer. */
	private static boolean canPark(int fb) {
		int from = parkEnc != 0L ? parkPass : passId, fromFb = parkEnc != 0L ? parkFb : encFb;
		if (!PARK || fb <= 0 || fromFb <= 0 || fb == fromFb || soloPass != from || progPass == from || Programs.current != null || partN[frame] + heldCbs > 6) {
			return false;
		}
		Fbo a = fbos.get(fromFb), b = fbos.get(fb);
		if (a == null || b == null || a.draw.length != 1 || b.draw.length != 1 || a.draw[0] < 0 || b.draw[0] < 0) {
			return false;
		}
		Tex at = textures.get(a.color[a.draw[0]]), bt = textures.get(b.color[b.draw[0]]);
		if (at == null || bt == null || at == bt || at.mtl == 0L || bt.mtl == 0L || bt.readPass == from || a.depthTex != 0 || b.depthTex != 0) {
			return false;
		}
		Long ad = renderbuffers.get(a.depth), bd = renderbuffers.get(b.depth);
		return ad == null || !ad.equals(bd);
	}

	private static void park() {
		flushBatch();
		Fbo f = fbos.get(encFb);
		parkColor = textures.get(f.color[f.draw[0]]).mtl;
		parkDepth = cmdDepth;
		parkEnc = renc;
		parkCmd = cmd;
		parkFb = encFb;
		parkPass = passId;
		renc = cmd = 0L;
		encFb = -1;
	}

	/** Ends the parked pass and commits it ahead of the current command buffer, which nobody has committed yet: GL's order. */
	private static void unpark() {
		if (parkEnc != 0L) {
			send(parkEnc, "endEncoding");
			parkEnc = 0L;
			commitPart(parkCmd);
		}
	}

	/** Commits a command buffer of this frame that is not its last; retire waits for it too. */
	private static void commitPart(long cb) {
		sendHeld();
		send(cb, "commit");
		partCmd[frame][partN[frame]++] = cb;
	}

	/** Goes on with the parked pass, after the passes recorded since. */
	private static void resume() {
		endPass(); // with a clear still held for the other framebuffer
		if (cmd != 0L) {
			if (heldOld) {
				sendHeld();
			}
			if (skipNow && !cmdOther && cmdColor != 0L) {
				hold(cmd, cmdColor, cmdDepth);
			} else {
				commitPart(cmd);
			}
		}
		cmd = parkCmd;
		cmdOther = false; // it has that pass alone
		cmdColor = parkColor;
		cmdDepth = parkDepth;
		renc = parkEnc;
		parkEnc = 0L;
		encFb = lastPassFb = parkFb;
		passId = soloPass = parkPass;
		Fbo f = fbos.get(encFb);
		Tex t = textures.get(f.color[f.draw[0]]);
		passColor[0] = t.mtl;
		encFormats[0] = t.format;
		encColors = 1;
		encW = t.w;
		encH = t.h;
		encDepth = f.depth != 0 && renderbuffers.get(f.depth) != null;
		freshEncoder();
	}

	private static long blit() {
		if (benc == 0L) {
			flushWindow();
			endEncoders();
			benc = send(cmd(), "blitCommandEncoder");
		}
		return benc;
	}

	/** Commits what has been recorded and waits for it (read-backs). */
	private static void finish() {
		endEncoders();
		if (cmd != 0L) {
			sendHeld();
			send(cmd, "commit");
			send(cmd, "waitUntilCompleted");
			send(cmd, "release");
			cmd = 0L;
		}
	}

	// ---------------------------------------------------------------- per-frame transient memory

	private static final int FRAMES = 4; // lunar-pace: most frames the CPU may be ahead of the GPU; frames (2..FRAMES) is the number in use
	static int frames = 2; // the CPU runs at most one frame ahead of the GPU (input latency)
	private static final long[] frameCmd = new long[FRAMES];
	private static final long[] frameCommit = new long[FRAMES]; // lunar-pace: when the frame was committed, and whether it carried a present
	private static final boolean[] frameShown = new boolean[FRAMES];
	private static final int[] frameSeq = new int[FRAMES]; // the frame last recorded in each slot
	private static final int[] frameRow = new int[FRAMES], frameFile = new int[FRAMES]; // lunar-perf: the frame's row in the recording
	@SuppressWarnings("unchecked")
	private static final ArrayList<Ring>[] rings = new ArrayList[] {new ArrayList<Ring>(), new ArrayList<Ring>(), new ArrayList<Ring>(), new ArrayList<Ring>()};
	private static int frame, ringIdx;
	static long rBuf, rOff;
	private static long rAddr;
	private static ByteBuffer rView;

	private static final class Ring {
		final long buf, size, addr;
		final ByteBuffer view;
		long used;

		Ring(long size) {
			this.size = size;
			buf = objc_msgSend(device, sel("newBufferWithLength:options:"), size, 0L);
			addr = send(buf, "contents");
			view = Objc.view(addr, size);
		}
	}

	private static void alloc(long len) {
		ArrayList<Ring> rs = rings[frame];
		for (; ringIdx < rs.size(); ringIdx++) {
			Ring r = rs.get(ringIdx);
			long o = (r.used + 15) & ~15L;
			if (o + len <= r.size) {
				r.used = o + len;
				rBuf = r.buf;
				rOff = o;
				rView = r.view;
				rAddr = r.addr;
				return;
			}
		}
		Ring r = new Ring(Math.max(8L << 20, (len + 0xFFFF) & ~0xFFFFL));
		ftRingAllocs++; // lunar-perf: counter for the frame-time recorder
		rs.add(r);
		r.used = len;
		rBuf = r.buf;
		rOff = 0;
		rView = r.view;
		rAddr = r.addr;
	}

	/** Copies native memory into transient GPU memory; result in rBuf/rOff. */
	static void copyIn(long src, long len) {
		alloc(len);
		Objc.memcpy(rAddr + rOff, src, len);
	}

	// ---------------------------------------------------------------- presentation

	private static long layer;
	private static int layerW, layerH; // size of the drawables to come; under AP_LAYER
	private static long defColor, defDepth;
	private static int defW, defH;
	private static boolean vsync = true;

	private static void syncDefault() {
		int w = Math.max(1, Win.getWidth()), h = Math.max(1, Win.getHeight());
		if (w == defW && h == defH) {
			return;
		}
		if (encFb == 0) {
			endEncoders();
		}
		dropWindow();
		if (defColor != 0L) {
			send(defColor, "release");
			send(defDepth, "release");
		}
		defColor = newTexture(w, h, 1, BGRA8);
		defDepth = newTexture(w, h, 1, DEPTH32F);
		defW = w;
		defH = h;
		if (layer != 0L) {
			synchronized (AP_LAYER) { // lunar-async: not while the present thread holds a drawable of the old size
				Objc.drawableSize(layer, w, h);
				layerW = w;
				layerH = h;
				objc_msgSend(layer, sel("setContentsScale:"), (double)retinaScale); // lunar-retina: drawable pixels per point
			}
		}
	}

	// lunar-retina: Graft renders one pixel per point (1800x1100 for an 1800x1100 window on a 2x display, then the
	// display doubles it). With retina=true in config/graft.properties (or -Dgraft.retina=true) the window reports its
	// size in real pixels, so the game renders at the panel's resolution: four times the pixels on a 2x display. The
	// file is re-read when it changes, so the setting can be flipped while the game runs (the game sees a resize).
	static boolean retinaOn = "true".equals(System.getProperty("graft.retina"));
	private static int retinaScale = 1;
	private static long retinaCheckedAt, retinaStamp = -1L, retinaKey;
	private static java.io.File retinaFile;

	/** config/graft.properties, null when Graft's own setting for it cannot be read. */
	static java.io.File configFile() {
		if (retinaFile == null) {
			try {
				java.lang.reflect.Field f = Class.forName("dev.graft.legacy.Scale").getDeclaredField("file");
				f.setAccessible(true);
				retinaFile = (java.io.File)f.get(null);
			} catch (ReflectiveOperationException | LinkageError e) {
				return null;
			}
		}
		return retinaFile;
	}

	/** The settings screen wrote the file: read it now, not up to a second later. */
	static void configChanged() {
		retinaCheckedAt = 0L;
		retinaStamp = -1L;
		pixelScale();
	}

	/** Pixels per point the game should render at: 1, or the display's scale when the retina setting is on. */
	static int pixelScale() {
		long now = System.nanoTime();
		if (retinaCheckedAt != 0L && now - retinaCheckedAt < 1000000000L) {
			return retinaScale;
		}
		retinaCheckedAt = now;
		try {
			if (configFile() != null && retinaFile.lastModified() != retinaStamp) {
				retinaStamp = retinaFile.lastModified();
				java.util.Properties p = new java.util.Properties();
				try (java.io.FileReader r = new java.io.FileReader(retinaFile)) {
					p.load(r);
				}
				String v = p.getProperty("retina");
				if (v != null) {
					retinaOn = "true".equalsIgnoreCase(v.trim());
				}
				v = p.getProperty("frameBlend"); // lunar-blend
				if (v != null) {
					blendOn = "true".equalsIgnoreCase(v.trim());
				}
				v = p.getProperty("displayLock"); // lunar-perf: see paceLimiter
				if (v != null) {
					paceLock = "true".equalsIgnoreCase(v.trim());
				}
				v = p.getProperty("frameGrid"); // lunar-pace: see gridMode (off, auto, or frames per refresh)
				if (v != null) {
					v = v.trim().toLowerCase();
					int m = v.equals("auto") || v.equals("true") ? 1 : v.matches("[2-8]") ? Integer.parseInt(v) : 0;
					if (m != gridMode) {
						gridMode = m;
						gridReset();
					}
				}
				v = p.getProperty("lateDraw"); // lunar-late
				if (v != null && lateOn != "true".equalsIgnoreCase(v.trim())) {
					lateOn = !lateOn;
					gridReset();
				}
				v = p.getProperty("frameGridMax"); // lunar-pace: most frames per refresh in automatic mode
				if (v != null && v.trim().matches("[1-8]") && Integer.parseInt(v.trim()) != gridMax) {
					gridMax = Integer.parseInt(v.trim());
					gridReset();
				}
				v = p.getProperty("gpuPacing"); // lunar-pace: see paceGpu
				if (v != null) {
					paceGpu = "true".equalsIgnoreCase(v.trim());
				}
				v = p.getProperty("presentSync"); // lunar-pace: see paceDispSync
				if (v != null && paceDispSync != "true".equalsIgnoreCase(v.trim())) {
					paceDispSync = !paceDispSync;
					layerMode();
				}
				v = p.getProperty("asyncPresent"); // lunar-async: see paceAsync
				if (v != null) {
					paceAsync = "true".equalsIgnoreCase(v.trim());
				}
				v = p.getProperty("skipUnseen"); // lunar-unseen
				if (v != null && skipOn != "true".equalsIgnoreCase(v.trim())) {
					skipOn = !skipOn;
					gridReset();
				}
				v = p.getProperty("drawableFirst"); // lunar-early: see earlyOn
				if (v != null && earlyOn != "true".equalsIgnoreCase(v.trim())) {
					earlyOn = !earlyOn;
					layerMode();
				}
				v = p.getProperty("vsyncClock"); // lunar-clock: see clockOn
				if (v != null) {
					clockOn = "true".equalsIgnoreCase(v.trim());
				}
				v = p.getProperty("vsyncBeat"); // lunar-beat: see beatOn
				if (v != null) {
					beatConfig("true".equalsIgnoreCase(v.trim()));
				}
				try {
					beatAim = Math.max(-6000, Math.min(800, Integer.parseInt(p.getProperty("vsyncAim", "0").trim()))) * 1000L;
					freeAim = Math.max(-8000, Math.min(800, Integer.parseInt(p.getProperty("lowLatencyAim", "0").trim()))) * 1000L;
					freeAimWindow = Math.max(-8000, Math.min(800, Integer.parseInt(p.getProperty("lowLatencyAimWindow", "-3000").trim()))) * 1000L;
					beatAimWindow = Math.max(-8000, Math.min(800, Integer.parseInt(p.getProperty("vsyncAimWindow", "-5000").trim()))) * 1000L;
					beatSpin = Math.max(0, Math.min(4000, Integer.parseInt(p.getProperty("vsyncSpin", "1000").trim()))) * 1000L;
				} catch (NumberFormatException e) {
					// as it was
				}
				realtimeOn = !"false".equalsIgnoreCase(p.getProperty("vsyncRealtime", "true").trim());
				freeOn = "true".equalsIgnoreCase(p.getProperty("lowLatencyFree", "false").trim());
				beatBattery = "true".equalsIgnoreCase(p.getProperty("vsyncBeatBattery", "false").trim());
				beatTicks = "true".equalsIgnoreCase(p.getProperty("vsyncTicks", "false").trim());
				v = p.getProperty("renderPriority"); // lunar-prio: see prioOn
				if (v != null) {
					prioOn = "true".equalsIgnoreCase(v.trim());
				}
			}
			if (!retinaOn) {
				retinaScale = 1;
			} else if (retinaScale == 1 || Win.isActive()) { // the main screen is the game's screen while it is in front
				if (retinaKey == 0L) {
					retinaKey = send(nsString("backingScaleFactor"), "retain");
				}
				long screen = send(cls("NSScreen"), "mainScreen");
				double f = screen == 0L ? 1.0 : paceDouble(screen, retinaKey);
				retinaScale = f >= 1.5 && f <= 4.0 ? (int)Math.round(f) : 1;
			}
		} catch (Throwable t) {
			retinaScale = 1;
		}
		return retinaScale;
	}

	/** The window's CAMetalLayer (see {@link Win}). */
	static void setLayer(long l) {
		dropDrawable(); // of the layer before
		layer = l;
		send(l, "setDevice:", device);
		send(l, "setPixelFormat:", BGRA8);
		send(l, "setFramebufferOnly:", 1L);
		send(l, "setOpaque:", 1L);
		layerMode(); // lunar-perf: drawable count (was always 2, see drawables()) and display sync
		defW = defH = -1;
		syncDefault();
	}

	static void setVSync(boolean enabled) {
		vsync = enabled;
		layerMode(); // lunar-perf
	}

	// lunar-pace: paceDispSync = presents go through the display-synced path (as with vsync on) while the game loop stays
	// free: only the one frame per refresh that is handed over touches a drawable. paceDrawables forces 2 or 3 drawables.
	// Live: fields 10 and 11 of the pacing file; presentSync in config/graft.properties, -Dgraft.presentSync.
	// On by default since the recorder reads when a frame really appeared on screen (Pt, the display's report for each
	// drawable): with display sync off macOS showed the frames in bunches whatever the game did, two in one refresh and
	// then nothing for two to four (15 s, 3600x2200, no limit: 498 of 1096 frames one refresh after the one before, 361
	// in the same refresh, 237 two to four later), and on some days the display's refresh times themselves came at
	// irregular moments, which took the frame grid's clock away (game-time steps off: 695 of 1430). Display-synced, same
	// scene: 1194 of 1196 one refresh apart with the grid at two per refresh, 238.8 fps; 1426 of 1432 without the grid.
	// The earlier comparison that found this path worse looked only at the game's side.
	static boolean paceDispSync = !"false".equals(System.getProperty("graft.presentSync"));
	static int paceDrawables;

	// lunar-early: with vsync the drawable is taken before the frame that goes into it is begun. A frame that was finished
	// first and then waited for its drawable had read the mouse 5.4 ms too early. With the drawable in hand the wait comes
	// before the input is read (Win.update). It needs a third drawable: the display keeps the others for longer than a
	// refresh. Measured in game (3600x2200, 120 Hz), from the start of a frame to the screen:
	//   fullscreen, 3 drawables: 24.0 ms at 120 fps, every one of 600 frames a refresh apart; without this 32.2 ms
	//   fullscreen, 2 drawables: 39 fps; without this 56 fps (so vsync in fullscreen needs the third one in any case)
	//   a window,   3 drawables: 32.4 ms at 120 fps, a frame queues; without this, 2 drawables, 32.3 ms: no worse
	//   a window,   2 drawables: 80 fps
	// (3600x2200 is the size in a window; full screen is 3600x2256. The fullscreen runs above had the game in fullscreen by
	// its own option, but maybe not the window: Win.setFullscreen did not pick up the new size then.)
	// drawableFirst in config/graft.properties, -Dgraft.drawableFirst; field 17 of the pacing file.
	static volatile boolean earlyOn = !"false".equals(System.getProperty("graft.drawableFirst"));
	// The same without vsync, where the present thread takes the drawable ahead (apTake). Off: not shown to help yet.
	// Handed over up to 5.5 ms after a refresh a frame is on screen at the third refresh, from 6.5 ms on at the fourth (GPU
	// done 1.5 ms after the hand-over), and frames are handed over at 7 to 8 ms: 26 ms from start to screen. Aimed at an
	// earlier edge (paceBoundary -2000) it was 24.4 ms. earlyEdge stands in for paceBoundary here.
	// -Dgraft.drawableFirstFree=true; 2 in field 17 of the pacing file, the edge in us in field 18.
	static volatile boolean earlyFree = Boolean.getBoolean("graft.drawableFirstFree");
	static long earlyEdge = Integer.getInteger("graft.earlyEdge", -500) * 1000L;
	// lunar-clock: with vsync, frames are started by the display's clock (the grid of lateDraw, one place per refresh), not
	// by when a drawable comes back. Off: it was meant to empty the queue of finished frames and save a refresh, and did
	// not. In fullscreen a frame is on screen at the third refresh either way; all there is to gain is a later start
	// (earlyEdge), which costs refreshes. Measured (fullscreen, 3 drawables, 120 Hz, 3600x2200, GPU 7 ms a frame at the
	// clock it picks for this load), start of a frame to the screen: without this 24.0 ms; edge 1500: 23.3 ms, 3 of 597
	// refreshes missed; 2500: 22.2 ms, 7 of 593; 3300: 21.2 ms, 26 of 573; 4000: 20.3 ms, 62 of 538; -500: 79 fps.
	// vsyncClock in config/graft.properties, -Dgraft.vsyncClock; field 19 of the pacing file.
	static volatile boolean clockOn = Boolean.getBoolean("graft.vsyncClock");

	private static boolean clock() {
		return clockOn && earlyOn && vsync && PRESENT_PACING;
	}

	// lunar-beat: with vsync in fullscreen a frame handed over by 0.85 ms after a refresh is on screen two refreshes after it,
	// a later one three (Pt, every recording of 2026-12-29). The drawable for the next frame comes back 1.04 ms after a
	// refresh, just too late, so a frame begun then takes 24 ms. Here it is begun so late that its render thread work ends
	// beatAim after the next refresh instead: 16 ms and that work. A frame that runs a game tick (20 a second) takes several
	// times as long as the others, so the ticks are foretold and those frames begun earlier.
	// Measured in game, 18 s each, fullscreen at 3600x2256, start of a frame to the screen: off 24.1 ms, 16 of 2144 refreshes
	// late; aim 0 spin 1000: 12.9 ms, 3 of 2154; aim 0 spin 1500: 11.7 ms, 7 of 2147; aim -300 spin 500: 14.3 ms, 12 of 2145.
	// There a frame is on screen one refresh after its own, at 3600x2200 (earlier the same day) it was two. The spinning and
	// the real-time thread cost CPU time: 44% of a core for the game against 18%.
	// CAMetalDisplayLink with a frame latency of 1 gave the same 24.1 ms (in game, 120 fps), so it is not used.
	// vsyncBeat, vsyncAim, vsyncSpin, vsyncRealtime, vsyncTicks in config/graft.properties; fields 20 to 24 of the pacing file.
	static volatile boolean beatOn = Boolean.getBoolean("graft.vsyncBeat");
	// In a window a frame is composited and needs its GPU work done well before the refresh, or it is on screen three
	// refreshes later, not two (6 s each, 3600x2200): off 32.5 ms, 119 fps, 3 of 716 late; aim 0: 104 fps, 95 of 621;
	// -2000: 113 fps, 41 of 677; -5000: 26.4 ms, 119 fps, 3 of 714; -6000: 27.2 ms, 8 of 711. So it has an aim of its own.
	static volatile long beatAimWindow = -5000000L;
	static volatile boolean beatBattery; // also while the computer runs on its battery
	static volatile long beatAim = 0L, beatSpin = 1000000L; // ns; waiting without sleep keeps the core's clock up
	static volatile boolean beatTicks, realtimeOn = true;
	private static final long LATCH = 800000L, TICK = 50000000L; // measured at 850 to 900 us for the command buffer's kernel end
	private static final long[] beatWork = new long[128]; // 0-63 frames without a tick, 64-127 with one
	private static final int[] beatAt = new int[2];
	private static long beatRefresh, beatFrom, beatCommit, tickBase;
	private static boolean beatTicked, realtimeIs;
	private static int tickOdd;
	private static final long[] beatFor = new long[16], beatShown = new long[2]; // the refresh a frame was handed over for
	private static long beatSeq, beatJudged; // frames handed over; reports of older ones than beatJudged say nothing new
	private static long beatDrainAt, beatDrainGap = 15L, beatDrained; // frames: no draining before, the wait after the next, when it was
	private static boolean beatFull, onBattery;
	private static long batteryAt;
	static int ftBeatLate, ftBeatDrained;

	private static boolean beat() {
		return beatOn && earlyOn && vsync && PRESENT_PACING && (beatBattery || !onBattery);
	}

	/** The refresh the next frame is made for: one for each, and one it can still make. */
	static long beatTarget(long last, long now, long work, long v, long period, long aim) {
		long next = v + (Math.floorDiv(last + period / 2L - v, period) + 1L) * period;
		return Math.max(next, v - Math.floorDiv(v + aim - now - work, period) * period);
	}

	/** When to begin the frame for that refresh; tick = when the next game tick is due, 0 = not known. */
	static long beatBegin(long target, long aim, long plain, long ticked, long tick) {
		long late = target + aim - plain, early = Math.min(late, target + aim - ticked);
		return tick == 0L || tick <= early ? early : tick <= late ? Math.max(early, tick - 300000L) : late;
	}

	/** The time that all but the longest few of these frames keep within. */
	private static long beatNeed(int kind, int of) {
		int n = Math.min(beatAt[kind], 64);
		if (n < 8) {
			return kind == 0 && of > 2 ? 1500000L : 3000000L;
		}
		long[] a = java.util.Arrays.copyOfRange(beatWork, kind * 64, kind * 64 + n);
		java.util.Arrays.sort(a);
		return Math.max(200000L, Math.min(a[n - 1 - n / of], 6500000L));
	}

	/** Whether the window is a full screen of its own, where the display takes the frames without compositing them. */
	private static boolean fullscreen() {
		long view = send(layer, "delegate"), window = view == 0L ? 0L : send(view, "window");
		return window != 0L && (send(window, "styleMask") & 1L << 14) != 0L;
	}

	/** After a refresh left out in vain, or for a moment only, the next one waits twice as long: each shows a frame twice. */
	static long beatDrainGap(long gap, long since) {
		return since < 240L ? Math.min(gap * 2L, 1200L) : 15L;
	}

	/** Whether frames can be begun by the display's clock now. */
	private static boolean beatReady(long now) {
		long v = paceVsync, period = pacePeriod;
		if ((frameNumber & 15) == 0) {
			try {
				gridFront = Win.isActive();
			} catch (Throwable t) {
				gridFront = true;
			}
			boolean full = fullscreen();
			if (full != beatFull) {
				beatFull = full;
				beatRefresh = 0L; // another aim, another queue
			}
		}
		boolean slow = paceLimitFrame == frameNumber - 1 && paceLimitFps < (1000000000L + period / 2L) / period;
		if (slow || !gridFront || paceSync != 1 || v == 0L || now - v > 250000000L || v - now > period) {
			beatRefresh = 0L;
			return false;
		}
		return true;
	}

	private static void beatEnter(long now) {
		beatRefresh = now + 2L * pacePeriod; // whatever is queued is shown meanwhile
		beatJudged = beatDrainAt = ++beatSeq;
		beatDrainGap = 15L;
		beatDrained = beatSeq - 240L;
		beatAt[0] = beatAt[1] = 0;
		tickBase = 0L;
	}

	/** Learns from the frame that has just ended how long one takes, and when the ticks come. */
	private static void beatLearn() {
		int kind = beatTicked ? 1 : 0;
		beatWork[kind * 64 + (beatAt[kind]++ & 63)] = beatCommit - beatFrom;
		if (beatTicked) {
			long off = tickBase == 0L ? 0L : Math.floorMod(beatFrom - tickBase + 2000000L, TICK) - 2000000L;
			if (tickBase == 0L || off > 12000000L && ++tickOdd >= 3) {
				tickBase = beatFrom;
				tickOdd = 0;
			} else if (off <= 12000000L) { // a tick runs in the first frame begun after it is due
				tickOdd = 0;
				tickBase = beatFrom - Math.max(0L, off - 20000L);
			}
		}
	}

	/** The frame that has just ended was handed to the display: is its refresh used up, or more than that? */
	private static void beatHanded() {
		long period = pacePeriod;
		// Handed over too late for its refresh it takes the next frame's; without leaving that one out every
		// frame from then on would wait a refresh longer.
		while (beatCommit > beatRefresh + LATCH) {
			beatRefresh += period;
			ftBeatLate++;
		}
		beatFor[(int)beatSeq & 15] = beatRefresh;
		// On screen a refresh later than it can be (one after its own in fullscreen, two in a window): one waits in the
		// queue ahead of every frame, for good. Leaving one refresh out here empties it; the display has a frame for each
		// refresh all the same.
		Beat.shown0(beatShown);
		long seq = beatShown[0];
		if (seq >= beatJudged && beatSeq >= beatDrainAt && beatSeq - seq < 16L
				&& beatShown[1] - beatFor[(int)seq & 15] > (beatFull ? period * 3L / 2L : period * 5L / 2L)) {
			beatDrainGap = beatDrainGap(beatDrainGap, beatSeq - beatDrained);
			beatDrained = beatSeq;
			beatDrainAt = beatSeq + beatDrainGap;
			beatRefresh += period;
			beatJudged = beatSeq + 1L;
			ftBeatDrained++;
		}
		beatSeq++;
	}

	/** When the frame for this refresh is to begin. */
	private static long beatStart(long target, long aim, boolean ticks) {
		long tick = tickBase == 0L || !ticks ? 0L : tickBase + (Math.floorDiv(beatFrom - tickBase, TICK) + 1L) * TICK;
		return beatBegin(target, aim, beatNeed(0, 20), beatNeed(1, 20), tick);
	}

	private static void beatSleep(long start, long end) {
		for (long left; (left = start - beatSpin - System.nanoTime()) > 60000L;) {
			java.util.concurrent.locks.LockSupport.parkNanos(left - 50000L);
			if (Thread.currentThread().isInterrupted()) {
				break;
			}
		}
		long now;
		while ((now = System.nanoTime()) < start) {
			// see beatSpin
		}
		ftSlept += now - end;
		beatFrom = paceBegan = now;
	}

	/** Waits for the start of the next frame. False = not now. */
	private static boolean beatWait() {
		long end = System.nanoTime();
		if (!beatReady(end)) {
			return false;
		}
		if (beatRefresh != 0L) {
			beatLearn();
			beatHanded();
		} else {
			beatEnter(end);
		}
		beatRefresh = beatTarget(beatRefresh, end, beatNeed(0, 2), paceVsync, pacePeriod, LATCH - 50000L);
		beatSleep(beatStart(beatRefresh, beatFull ? beatAim : beatAimWindow, beatTicks), end);
		gridStart = 0L;
		return true;
	}

	// lunar-free: the same without vsync. The game makes several frames a refresh (freeK, found by trying), evenly spaced,
	// and the last one of them is begun like the one frame of lunar-beat and is the one that is shown, with the others mixed
	// into it where frameBlend is on. The render thread hands it over itself, with the command buffer it is drawn by; its
	// drawable has been waited for by a thread of its own (fetchRun), so the game never waits for the display.
	// lowLatencyFree, lowLatencyAim, lowLatencyAimWindow in config/graft.properties; field 25 of the pacing file.
	static volatile boolean freeOn = Boolean.getBoolean("graft.lowLatencyFree"), freeRealtime;
	static volatile long freeAim = 0L, freeAimWindow = -3000000L;
	private static boolean freeIs, freeShow;
	static int freeK = 2;
	private static int freeWin, freeOver, freeCalm, freeNeed = 1;
	static int ftFreeNone;

	private static boolean free() {
		return freeOn && beatOn && earlyOn && !vsync && PRESENT_PACING && paceDispSync && !lateOn && !paceSplit && (beatBattery || !onBattery);
	}

	/** Every 60 shown frames: one a refresh less when the shown frame was held up by the one before it, else one more now and then. */
	static int freeStep(int k, int most, int over) {
		if (k > most) {
			return Math.max(1, most);
		}
		if (over >= 6 && k > 1) {
			freeCalm = 0;
			freeNeed = Math.min(freeNeed * 2, 64);
			return k - 1;
		}
		if (over < 6 && k < most && ++freeCalm >= freeNeed) {
			freeCalm = 0;
			return k + 1;
		}
		return k;
	}

	/** shown = the frame that has just ended went to the display. */
	private static boolean freeWait(boolean shown) {
		long end = System.nanoTime(), period = pacePeriod;
		if (!beatReady(end)) {
			return false;
		}
		boolean next = freeShow;
		if (beatRefresh != 0L) {
			beatLearn();
			if (shown) {
				beatHanded();
			}
		} else {
			beatEnter(end);
			next = true;
		}
		long work = beatNeed(0, 2);
		if (next) {
			beatRefresh = beatTarget(beatRefresh, end, work, paceVsync, period, LATCH - 50000L);
		} else { // the same one, unless it cannot be made any more
			beatRefresh = beatTarget(beatRefresh - period, end, work, paceVsync, period, LATCH - 50000L);
		}
		long start = beatStart(beatRefresh, beatFull ? freeAim : freeAimWindow, beatTicks);
		int most = gridMax;
		if (paceLimitFrame == frameNumber - 1) {
			most = (int)Math.max(1L, Math.min(most, paceLimitFps * period / 1000000000L));
		}
		if (gridMode >= 2) {
			freeK = Math.min(gridMode, most);
		}
		long step = period / freeK, places = freeK < 2 ? 0L : Math.floorDiv(start - end, step);
		freeShow = places <= 0L;
		if (freeShow) {
			freeWin++;
			if (end > start + 200000L) {
				freeOver++;
			}
			if (freeWin >= 60) {
				if (gridMode < 2) {
					freeK = freeStep(freeK, most, freeOver);
				}
				freeWin = freeOver = 0;
			}
		}
		beatSleep(freeShow ? start : start - places * step, end);
		gridStart = beatFrom; // the limiter has nothing left to do
		gridK = freeK;
		gridShow = freeShow;
		ftGrid++;
		return true;
	}

	private static final Object FETCH = new Object();
	private static Thread fetchThread;
	private static boolean fetchOn, fetchWant; // under FETCH, as the next two lines
	private static long fetched; // a retained drawable
	private static int fetchedW, fetchedH;

	private static void fetchRun() {
		try {
			for (;;) {
				synchronized (FETCH) {
					while (!fetchOn || !fetchWant) {
						FETCH.wait();
					}
				}
				long d, p = objc_autoreleasePoolPush();
				int w, h;
				try {
					synchronized (AP_LAYER) { // a resize comes before or after
						w = layerW;
						h = layerH;
						d = send(layer, "nextDrawable");
						if (d != 0L) {
							send(d, "retain");
						}
					}
				} finally {
					objc_autoreleasePoolPop(p);
				}
				synchronized (FETCH) {
					if (d == 0L) {
						FETCH.wait(5L);
					} else if (fetchOn) {
						fetched = d;
						fetchedW = w;
						fetchedH = h;
						fetchWant = false;
						FETCH.notifyAll();
					} else {
						send(d, "release");
					}
				}
			}
		} catch (Throwable t) {
			freeOn = false;
			LOG.warn("Graft: low latency without vsync switched off", t);
		}
	}

	private static void fetchSet(boolean on) {
		synchronized (FETCH) {
			fetchOn = fetchWant = on;
			if (!on && fetched != 0L) {
				send(fetched, "release");
				fetched = 0L;
			}
			if (on && fetchThread == null) {
				fetchThread = new Thread(MGL::fetchRun, "Graft drawables");
				fetchThread.setDaemon(true);
				fetchThread.start();
			}
			FETCH.notifyAll();
		}
	}

	/** Render thread: the drawable that has been waited for into its hand; false = there is none yet. */
	private static boolean fetchTake() {
		synchronized (FETCH) {
			if (fetched == 0L) {
				try {
					FETCH.wait(1L); // a moment's bad luck
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}
			if (fetched == 0L) {
				return false;
			}
			long d = fetched;
			fetched = 0L;
			fetchWant = true;
			if (fetchedW != layerW || fetchedH != layerH) {
				send(d, "release");
				FETCH.notifyAll();
				return false;
			}
			ndHeld = d;
			ndW = fetchedW;
			ndH = fetchedH;
			return true; // the thread is woken by fetchNext once this one has been handed over
		}
	}

	private static void fetchNext() {
		synchronized (FETCH) {
			FETCH.notifyAll();
		}
	}

	/** Render thread, once a frame. */
	private static void beatApply() {
		if (beatOn && !Beat.loaded()) {
			beatOn = false;
		}
		if (beatOn && !beatBattery) {
			long now = System.nanoTime();
			if (batteryAt == 0L || now - batteryAt > 5000000000L) {
				batteryAt = now;
				onBattery = Beat.battery0();
			}
		}
		boolean rt = realtimeOn && (beat() || freeRealtime && free()) && gridFront;
		if (rt != realtimeIs) {
			realtimeIs = rt;
			if (!Beat.realtime0(rt ? 8333333L : 0L, 3000000L, 6000000L)) {
				LOG.warn("Graft: no real-time thread");
			}
		}
	}

	private static void beatConfig(boolean on) {
		if (on != beatOn) {
			beatOn = on;
			beatRefresh = 0L;
		}
	}

	private static long ndHeld, ndWait; // retained; how long it took to get
	private static int ndW, ndH;
	private static boolean ndMissed;

	/** End of present() with vsync: waits for the next frame's drawable. */
	private static void takeDrawable() {
		if (!earlyOn || !vsync) {
			return;
		}
		long from = System.nanoTime();
		ndW = layerW;
		ndH = layerH;
		ndHeld = send(layer, "nextDrawable");
		if (ndHeld != 0L) {
			send(ndHeld, "retain");
		}
		ndMissed = ndHeld == 0L; // the window is not on screen: that took a second, present() does not try again
		ndWait = System.nanoTime() - from;
	}

	/** Where a refresh interval starts for frames to be handed over in, from the refresh. */
	private static long edge() {
		return earlyFree && apOn() || clock() ? earlyEdge : paceBoundary;
	}

	private static void dropDrawable() {
		if (ndHeld != 0L) {
			send(ndHeld, "release");
			ndHeld = 0L;
		}
		ndMissed = false;
	}

	/** The drawable for the finished frame: the one in hand, unless the window has another size by now. */
	private static long drawable() {
		long d = ndHeld;
		if (d != 0L && ndW == layerW && ndH == layerH) {
			ndHeld = 0L;
			send(d, "autorelease");
			return d;
		}
		boolean missed = ndMissed;
		dropDrawable();
		return missed ? 0L : send(layer, "nextDrawable");
	}

	private static void layerMode() {
		if (layer != 0L) {
			synchronized (AP_LAYER) { // lunar-async
				send(layer, "setMaximumDrawableCount:", drawables());
				send(layer, "setDisplaySyncEnabled:", vsync || paceDispSync ? 1L : 0L);
			}
		}
	}

	// lunar-perf: with 2 drawables and display sync off, a frame finished while the compositor still holds both drawables
	// (frame rate above the display's refresh rate) blocks in nextDrawable until the next refresh: about 15% of the render
	// thread's time in a native stack sample at 130 fps on a 120 Hz panel. With vsync off the layer gets CAMetalLayer's
	// default of 3; with vsync on it stays at 2 (lowest latency, the wait is the pacing) unless earlyOn. -Dgraft.drawables=2|3 forces one.
	private static final int DRAWABLES = Integer.getInteger("graft.drawables", 0);

	private static long drawables() {
		return paceDrawables == 2 || paceDrawables == 3 ? paceDrawables : DRAWABLES == 2 || DRAWABLES == 3 ? DRAWABLES : (vsync || freeIs) && earlyOn ? 3L : vsync || paceDispSync || !PRESENT_PACING ? 2L : 3L;
	}

	// lunar-perf: present pacing. A window on macOS is composited once per display refresh, so with vsync off every
	// frame beyond the refresh rate just waits in nextDrawable for a drawable to come back: the game is held at the
	// refresh rate anyway (measured: 76% of the render thread's time, a flat 120.0 fps on a 120 Hz panel) and with
	// 3 drawables a finished frame also queues behind another one. With vsync off, a frame is now handed to the
	// display only when the display can take one (once per refresh interval, on a fixed schedule); the frames in
	// between are rendered and dropped, so the game loop runs as fast as its own limit allows and the frame that is
	// shown is the newest. -Dgraft.presentPacing=false restores the blocking behaviour with 2 drawables.
	private static final boolean PRESENT_PACING = !"false".equals(System.getProperty("graft.presentPacing"));
	private static long presentDueAt, presentInterval, presentIntervalReadAt;
	static int ftPresented, ftPresentedStart, ftInactive;

	// lunar-perf: display-locked pacing. The fixed schedule above ran on its own clock, so against the display it
	// drifted: measured in a stand-alone window (130 frames a second on a 120 Hz panel) frames reached the screen
	// 15 to 34 ms after they were finished and about two refreshes a second showed no new frame, which is the
	// "lagging forward" judder. The window server takes whatever was handed over by about half a millisecond after
	// a refresh, so frames are now handed over once per refresh interval, counted from the display's own refresh
	// time (NSScreen.lastDisplayUpdateTimestamp, macOS 12+): same test, 18 to 24 ms and almost no empty refreshes.
	// A frame that ends in the 1.2 ms around that moment is held until it is past (it would land in either refresh).
	// The fixed schedule stays as the fallback when the refresh time cannot be read.
	private static long paceScreen, paceProc, paceKeyTs, paceKeyUp; // retained Objective-C objects
	private static int paceSync; // 0 = not tried yet, 1 = refresh times available, -1 = not available
	private static long paceOffset, paceVsync, paceVsyncReadAt, paceSlot = Long.MIN_VALUE / 2, paceLastFrame, paceGap0, paceGap1, paceGap2, paceDrawWait;
	private static long pacePeriod = 8333333L;
	static long paceBoundary = -200000L, paceHold = 1200000L; // ns: where a refresh interval starts, how long after that a frame is held
	static boolean paceNewer = !"false".equals(System.getProperty("graft.presentNewest"));
	static int ftHeld, ftNewer, ftMissed, ftUnsynced;

	// A double-valued property read through key-value coding (Graft's native calls cannot return a double).
	private static double paceDouble(long obj, long key) {
		long num = send(obj, "valueForKey:", key);
		if (num == 0L) {
			return 0.0;
		}
		String v = string(send(num, "stringValue"));
		return v == null || v.isEmpty() ? 0.0 : Double.parseDouble(v);
	}

	private static void paceSetup(long screen) {
		if (paceSync < 0) {
			return;
		}
		if (paceKeyTs == 0L) {
			paceKeyTs = send(nsString("lastDisplayUpdateTimestamp"), "retain");
			paceKeyUp = send(nsString("systemUptime"), "retain");
			paceProc = send(cls("NSProcessInfo"), "processInfo");
		}
		if (screen == 0L || paceProc == 0L || (send(screen, "respondsToSelector:", sel("lastDisplayUpdateTimestamp")) & 0xFFL) == 0L) {
			paceSync = -1;
			return;
		}
		if (screen != paceScreen) {
			send(screen, "retain");
			if (paceScreen != 0L) {
				send(paceScreen, "release");
			}
			paceScreen = screen;
		}
		// The refresh time is in seconds since boot; find what System.nanoTime read at the same moment.
		long best = Long.MAX_VALUE, offset = 0L;
		for (int i = 0; i < 3; i++) {
			long a = System.nanoTime();
			double up = paceDouble(paceProc, paceKeyUp);
			long b = System.nanoTime();
			if (up > 0.0 && b - a < best) {
				best = b - a;
				offset = a + (b - a) / 2L - (long)(up * 1e9);
			}
		}
		if (best == Long.MAX_VALUE) {
			paceSync = -1;
			return;
		}
		paceOffset = offset;
		paceSync = 1;
	}

	/** The display's last refresh. */
	private static void paceRefresh(long now) {
		if (paceVsync == 0L || now - paceVsyncReadAt > (ftData != null ? 0L : 3000000L)) { // every frame while recording

			paceVsyncReadAt = now;
			double ts = paceDouble(paceScreen, paceKeyTs);
			long v = ts <= 0.0 ? 0L : (long)(ts * 1e9) + paceOffset;
			if (v != 0L && paceVsync != 0L && v - paceVsync > pacePeriod * 3L / 2L && v - paceVsync < pacePeriod * 6L) {
				ftMissed += (int)((v - paceVsync + pacePeriod / 2L) / pacePeriod) - 1; // refreshes that showed nothing new
			}
			paceVsync = v;
		}
	}

	// 1 = hand this frame to the display, 0 = drop it, -1 = no usable refresh time (use the fixed schedule).
	private static int paceDue(long now) {
		paceRefresh(now);
		long v = paceVsync, period = pacePeriod;
		if (v == 0L || now - v > 250000000L || v - now > period) {
			return -1;
		}
		if (freeIs && beatRefresh != 0L) { // lunar-free
			if (!freeShow) {
				ftNewer++;
			}
			return freeShow ? 1 : 0;
		}
		long lat = paceGpu ? gpuLat : 0L, eff = now + lat; // lunar-pace: when the frame is ready for the display, see gpuLat
		long edge = edge(), start = v + edge + Math.floorDiv(eff - v - edge, period) * period; // this frame's refresh interval
		if (gridSlot && gridStart != 0L && gridK > 0) {
			// lunar-pace: on the grid the frame to show is the one that started in the grid's shown place, however long
			// it then took. The rules below judge by the hand-over time: an in-between frame that ran a game tick came
			// about 1 ms late, was taken for the last one before the refresh and was shown instead of the right frame
			// (measured: game time between shown frames 4.2 ms then 12.5 ms, 157 times in 15 s).
			if (!gridShow) {
				ftNewer++;
				return 0;
			}
			paceSlot = start;
			return 1;
		}
		if (start - paceSlot < period / 2L) {
			return 0; // that refresh already has its frame
		}
		long phase = eff - start;
		if (paceNewer) {
			long next, margin = 1000000L;
			if (gridStart != 0L && gridK > 0) {
				next = period / gridK; // on the grid the next frame ends one step later
				margin = paceSafety / 2L;
			} else {
				next = Math.max(paceGap0, Math.max(paceGap1, paceGap2));
				next += next / 4L + 300000L;
			}
			if (phase + next < period - margin) {
				ftNewer++; // the game is fast enough to finish a newer frame in time for the same refresh
				return 0;
			}
		}
		if (phase < paceHold) {
			long until = start + paceHold - lat;
			if (apOn()) {
				apHold = until; // lunar-async: the present thread holds it, the game goes on
			} else {
				while (System.nanoTime() < until) {
					// under 1.2 ms, a few times a second at most
				}
			}
			ftHeld++;
		}
		paceSlot = start;
		return 1;
	}

	// lunar-perf: frame limiter locked to the display. With the game's limit just above the refresh rate (130 on a
	// 120 Hz panel) the limiter and the display beat against each other: ten frames a second are dropped, and the
	// render thread sits in Win.sync for two thirds of every frame anyway (profiled: 68%). When the limit is between
	// the refresh rate and 1.25 times it, the limiter waits on the display's clock instead of its own: each frame is
	// started so that it ends just before the display takes one (start = hand-over point - longest of the last 16
	// frames' work - 0.7 ms). Every refresh then gets exactly one frame, the same age each time. Limits further away
	// (or unlimited) keep the ordinary limiter. Off by default (the frame counter then reads the refresh rate, not the
	// limit): displayLock=true in config/graft.properties, -Dgraft.displayLock=true or the live file turns it on.
	static boolean paceLock = "true".equals(System.getProperty("graft.displayLock")); // off unless asked for
	static long paceSafety = 700000L;
	private static long paceWorkStart;
	private static final long[] paceWork = new long[16];
	private static int paceWorkAt;
	static int ftLocked;

	/** Called by Win.sync; true = the wait for this frame was done here. */
	static boolean paceLimiter(int fps) {
		paceWorkStart = 0L;
		if (fps != paceLimitFps && paceLimitFps != 0) {
			gridReset(); // a new limit: what the grid learned under the old one no longer holds
		}
		paceLimitFps = fps; // lunar-pace: the game's limit, for gridWait
		paceLimitFrame = frameNumber;
		if (gridStart != 0L) {
			return true; // this frame already waited for its place on the display's clock (see gridWait)
		}
		if (!paceLock || vsync || !PRESENT_PACING || paceSync != 1 || paceVsync == 0L) {
			return false;
		}
		long period = pacePeriod, refresh = 1000000000L / period, v = paceVsync, now = System.nanoTime();
		if (fps < refresh || fps > refresh + refresh / 4L || now - v > 250000000L || v - now > period) {
			return false;
		}
		long work = 0L;
		for (int i = 0; i < paceWork.length; i++) {
			work = Math.max(work, paceWork[i]);
		}
		work = Math.min(work, period - 1000000L);
		// The first hand-over point this frame can still make, and the latest moment to start for it.
		long point = v + paceBoundary + Math.floorDiv(now + work + paceSafety - v - paceBoundary + period - 1L, period) * period;
		long start = point - paceSafety - work;
		while (start - System.nanoTime() > 1500000L) {
			try {
				Thread.sleep(1);
			} catch (InterruptedException e) {
				break;
			}
		}
		while (start - System.nanoTime() > 0L) {
			Thread.yield();
		}
		paceWorkStart = System.nanoTime();
		ftLocked++;
		return true;
	}


	// lunar-pace: what the display gets is a frame whose GPU work has finished, not one that has been handed over. The
	// hand-over rule above compared the commit time with the display's clock; the GPU finishes the frame some time later
	// (measured per shown frame: GPUEndTime of its command buffer minus the commit time), so a frame handed over late in
	// a refresh interval was not ready when the window server took its picture and that refresh showed nothing new.
	// paceGpu adds the measured delay (second longest of the last 8 shown frames) to the hand-over rule. Live: field 6 of
	// the pacing file, -Dgraft.paceGpu.
	static boolean paceGpu = !"false".equals(System.getProperty("graft.paceGpu", "false"));
	static boolean paceSplit = "true".equals(System.getProperty("graft.presentSplit")); // the present in a command buffer of its own
	private static long gpuKeyKs, gpuKeyKe, gpuKeyGs, gpuKeyGe; // retained key strings
	private static boolean gpuKeysBad;
	private static final long[] gpuLats = new long[8], gpuRuns = new long[32], gpuTmp = new long[32];
	private static int gpuLatAt, gpuRunAt;
	static long gpuLat, gpuRun; // ns: commit to GPU end of shown frames; a frame's GPU run (lower quartile of the last 32)

	/** A command buffer time (seconds since boot) on the System.nanoTime clock; 0 = not known. */
	private static long cmdTime(long cb, long key) {
		double sec = paceDouble(cb, key);
		return sec <= 0.0 ? 0L : (long)(sec * 1e9) + paceOffset;
	}

	/** A committed command buffer has completed: note when the GPU ran it (shown frames always, every frame while recording). */
	private static void cmdDone(long cb, long commit, boolean shown, int row, int file, int col) {
		long[] x = ftX;
		boolean rec = x != null && ftData != null && file == ftFiles && row >= 0 && row < FT_MAX;
		boolean run = gridMode != 0 || lateOn;
		if (!shown && !rec && !run || paceSync != 1 || gpuKeysBad) {
			return;
		}
		try {
			if (gpuKeyGe == 0L) {
				gpuKeyKs = send(nsString("kernelStartTime"), "retain");
				gpuKeyKe = send(nsString("kernelEndTime"), "retain");
				gpuKeyGs = send(nsString("GPUStartTime"), "retain");
				gpuKeyGe = send(nsString("GPUEndTime"), "retain");
				for (String k : new String[] {"kernelStartTime", "kernelEndTime", "GPUStartTime", "GPUEndTime"}) {
					if ((send(cb, "respondsToSelector:", sel(k)) & 0xFFL) == 0L) {
						gpuKeysBad = true; // asking for a key that is not there would raise in native code
						return;
					}
				}
			}
			long ge = cmdTime(cb, gpuKeyGe), gs = rec || run ? cmdTime(cb, gpuKeyGs) : 0L;
			if (col == 5 && gs != 0L && partEnd != 0L) {
				gs = ge - (Math.max(0L, ge - Math.max(gs, partEnd)) + partBusy); // lunar-park: the whole frame, without the gaps between its command buffers
			}
			if (shown && ge != 0L) {
				gpuLats[gpuLatAt++ & 7] = ge - commit;
				long a = 0L, b = 0L; // longest and second longest
				for (int i = 0; i < 8; i++) {
					long l = gpuLats[i];
					if (l > a) {
						b = a;
						a = l;
					} else if (l > b) {
						b = l;
					}
				}
				gpuLat = Math.max(0L, Math.min(b, pacePeriod * 3L / 4L));
			}
			if (run && ge != 0L && gs != 0L && col == 5) {
				// The frame that is shown can sit on the GPU until its drawable comes free (measured: up to a whole
				// refresh), and a queue behind it inflates the others, so the cost of a frame is the lower quartile.
				gpuRuns[gpuRunAt++ & 31] = Math.max(1L, ge - gs);
				if ((gpuRunAt & 7) == 0) {
					System.arraycopy(gpuRuns, 0, gpuTmp, 0, 32);
					java.util.Arrays.sort(gpuTmp);
					int z = 0;
					while (z < 32 && gpuTmp[z] == 0L) {
						z++;
					}
					gpuRun = 32 - z < 8 ? 0L : gpuTmp[z + (32 - z) / 4];
				}
			}
			if (rec) {
				int o = row * FTX_COLS + col;
				x[o] = cmdTime(cb, gpuKeyKs);
				x[o + 1] = cmdTime(cb, gpuKeyKe);
				x[o + 2] = gs;
				x[o + 3] = ge;
			}
		} catch (Throwable t) {
			gpuKeysBad = true;
		}
	}

	private static long partBusy, partEnd; // lunar-park: GPU time of the frame's earlier command buffers (overlaps counted once), when the last ended

	private static void partTimes(int slot) {
		partBusy = partEnd = 0L;
		if (partN[slot] == 0 || gpuKeyGe == 0L || gpuKeysBad || paceSync != 1 || gridMode == 0 && !lateOn && ftData == null) {
			return;
		}
		try {
			for (int i = 0; i < partN[slot]; i++) {
				long gs = cmdTime(partCmd[slot][i], gpuKeyGs), ge = cmdTime(partCmd[slot][i], gpuKeyGe);
				if (gs != 0L && ge > partEnd) {
					partBusy += ge - Math.max(gs, partEnd);
					partEnd = ge;
				}
			}
		} catch (Throwable t) {
			partBusy = partEnd = 0L;
		}
	}

	/** Waits for a frame's GPU work, so its transient memory can be used again. */
	private static void retire(int slot) {
		for (int i = 0; i < partN[slot]; i++) { // lunar-park: committed before the last one, but it need not wait for them
			send(partCmd[slot][i], "waitUntilCompleted");
		}
		partTimes(slot);
		long cb = frameCmd[slot];
		if (cb != 0L) { // 0: a frame that was held back and then needed, see sendHeld
			send(cb, "waitUntilCompleted");
			cmdDone(cb, frameCommit[slot], frameShown[slot], frameRow[slot], frameFile[slot], 5);
			send(cb, "release");
		}
		while (partN[slot] > 0) {
			send(partCmd[slot][--partN[slot]], "release");
		}
		frameCmd[slot] = 0L;
	}

	/** Changes how many frames the CPU may be ahead of the GPU (2..FRAMES); only between frames. */
	private static void setFrames(int n) {
		n = Math.max(2, Math.min(FRAMES, n));
		if (n == frames || cmd != 0L) {
			return;
		}
		sendHeld();
		for (int i = 0; i < FRAMES; i++) {
			if (busy(i)) {
				retire(i);
			}
			ChunkArena.completed(i); // lunar-terrain
		}
		frames = n;
		frame = 0;
		ArrayList<Ring> rs = rings[0];
		for (int i = 0, c = rs.size(); i < c; i++) {
			rs.get(i).used = 0;
		}
		ringIdx = 0;
	}

	// Present buffers of their own (paceSplit): kept until completed, only to read their GPU times.
	private static final long[] splitCmd = new long[4], splitCommit = new long[4];
	private static final int[] splitRow = new int[4], splitFile = new int[4];
	private static int splitAt;

	private static void splitDone(int i, boolean wait) {
		long cb = splitCmd[i];
		if (cb == 0L || !wait && send(cb, "status") < 4L) {
			return;
		}
		if (wait) {
			send(cb, "waitUntilCompleted");
		}
		cmdDone(cb, splitCommit[i], true, splitRow[i], splitFile[i], 9);
		send(cb, "release");
		splitCmd[i] = 0L;
	}

	private static void splitTrack(long cb, long commit, int row) {
		int i = splitAt++ & 3;
		splitDone(i, true); // four presents back: long done
		splitCmd[i] = cb;
		splitCommit[i] = commit;
		splitRow[i] = row;
		splitFile[i] = ftFiles;
	}

	// lunar-pace: frames on the display's clock. Measured in game (120 Hz panel, 3600x2200): with a 245 limit the game's
	// limiter ran on its own clock next to the display's 240 grid, so the frame that was shown slipped by one limiter
	// step about ten times a second (game time between shown frames 12.2 ms instead of 8.2, 123 of 1440 steps); without
	// a limit the loop was held by the shown frame's wait for its drawable and the steps were 6.3 to 10.4 ms.
	// gridWait (end of present) starts every frame on a grid of k frames per refresh interval, placed so that one frame
	// in k is handed over paceSafety before the display's refresh: that one is shown, the others only feed the game loop
	// and frame blending. The game time between shown frames is then exactly one refresh interval, as with VSync.
	// k is the limit divided by the refresh rate, rounded down (245 on a 120 Hz panel: 2, the counter reads 240), or
	// without a limit as many as the measured cost of a frame allows (render thread work and GPU run time), at most
	// gridMax. A limit under twice the refresh rate keeps the ordinary limiter (130 stays 130; displayLock is the opt-in
	// for one frame per refresh there). When more than one frame in ten runs past its step, k goes down by one (to one
	// frame per refresh, then off) and comes back up, more slowly each time, once the cost fits again.
	// gridMode: 0 = off, 1 = automatic, 2..8 = that many frames per refresh. Live: field 7 of the pacing file (field 12:
	// gridMax), frameGrid and frameGridMax in config/graft.properties, -Dgraft.frameGrid, -Dgraft.frameGridMax.
	// frameGridMax=1 gives one frame per refresh on the display's clock whenever the limit is at least twice the refresh
	// rate or off (the counter then reads the refresh rate).
	static int gridMode = Math.max(0, Math.min(8, Integer.getInteger("graft.frameGrid", 1)));
	static int gridMax = Math.max(1, Math.min(8, Integer.getInteger("graft.frameGridMax", 8))); // most frames per refresh in automatic mode
	static int gridBudget = 100; // percent of the refresh interval the frames may fill (live tuning only)
	// lunar-late: one frame per refresh, started as late as it can be. The start is the grid's own (see gridShift in
	// gridWait): the hand-over falls just before the display lets go of a drawable, and input is read after the wait
	// (Win.update). Counting back from the end of the GPU work instead started the frame 1 to 3 ms earlier for the same
	// refresh (measured in a window: 27 to 30 ms from start to screen against 26 to 27). It only holds the start back
	// where the GPU takes long: in game frames finished up to about 3 ms after a refresh were on screen with the ones
	// finished long before it, later ones often a refresh after them. So the GPU should typically be done lateAim after
	// the refresh. The GPU draws no frame that is not shown. Goes before gridMode, and other than frameGridMax=1 it takes
	// any limit from the refresh rate up and is not given up for late frames. A scene that does not fit into a refresh
	// runs free, where waiting for the next place would halve the frame rate. lateDraw in config/graft.properties,
	// -Dgraft.lateDraw; fields 15 and 16 of the pacing file (on, aim in us).
	static boolean lateOn = "true".equals(System.getProperty("graft.lateDraw"));
	static long lateAim = Integer.getInteger("graft.lateAim", 3000) * 1000L; // ns after the refresh the GPU should be done at
	private static boolean lateHeavy;
	private static int gridK, gridUp, gridUpNeed = 480, gridCalm, paceLimitFps, paceLimitFrame = -1, gridBusyAt, gridWorkAt, gridWin, gridWinOver, gridWinAll, gridWallAt, gridGrace, gridLateWins, gridShiftAt;
	private static long gridStart, gridLead = 3000000L, paceBegan, gridCpuLast, gridShownAt, gridShift;
	private static boolean gridFront = true, gridDropped, gridShow;
	static boolean gridSlot = !"false".equals(System.getProperty("graft.frameGridSlot")); // see paceDue; live: field 14 of the pacing file
	private static final long[] gridBusy = new long[32], gridWork = new long[16], gridTmp = new long[32], gridTmp2 = new long[16], gridWall = new long[32], gridIdle = new long[32], gridBlock = new long[16];
	static int ftGrid, ftGridOver, ftGridDrops;
	static long ftSlept, gridCost;

	/** Called by Win.sync after its own wait: the frame's work starts now. */
	static void paceSynced(long from) {
		long now = System.nanoTime();
		ftSlept += now - from;
		paceBegan = now;
	}

	static void gridReset() {
		gridK = gridUp = gridWin = gridWinOver = gridCalm = gridGrace = gridLateWins = 0;
		gridShift = 0L;
		gridUpNeed = 480;
		gridDropped = lateHeavy = false;
	}

	/** Frames per refresh interval with lateDraw: 1, or 0 while a frame does not fit into one. */
	private static int latePick(long period) {
		System.arraycopy(gridBusy, 0, gridTmp, 0, 32);
		java.util.Arrays.sort(gridTmp);
		long cost = Math.max(gridTmp[16], gpuRun); // the typical frame's
		if (gridK > 0 ? cost > period * 95L / 100L : lateHeavy && cost > period * 8L / 10L) {
			lateHeavy = true;
			gridUp = 0;
			return 0;
		}
		if (lateHeavy && ++gridUp < 60) {
			return 0;
		}
		lateHeavy = false;
		gridUp = 0;
		return 1;
	}

	/** lunar-clock: the render thread's typical frame fits into a refresh. */
	private static boolean clockFits(long period) {
		System.arraycopy(gridBusy, 0, gridTmp, 0, 32);
		java.util.Arrays.sort(gridTmp);
		return gridTmp[16] <= period * 9L / 10L;
	}

	// Frames per refresh interval for the next frame; 0 = no grid.
	private static int gridPick(long period) {
		if (clock()) { // lunar-clock
			boolean slow = paceLimitFrame == frameNumber - 1 && paceLimitFps < (1000000000L + period / 2L) / period;
			return slow || paceSync != 1 || paceVsync == 0L || !gridFront ? 0 : clockFits(period) ? 1 : 0;
		}
		if (gridMode == 0 && !lateOn || vsync || !PRESENT_PACING || paceSync != 1 || paceVsync == 0L || !gridFront) {
			gridUp = gridWin = gridWinOver = 0;
			return 0;
		}
		long refresh = (1000000000L + period / 2L) / period;
		boolean limited = paceLimitFrame == frameNumber - 1; // Win.sync ran since the last present: the game has a limit
		int kmax = limited ? (int)Math.min(8L, paceLimitFps / refresh) : 8;
		if (lateOn) {
			return kmax < 1 ? 0 : latePick(period); // a limit under the refresh rate keeps the ordinary limiter
		}
		if (gridMode >= 2) {
			return Math.min(gridMode, kmax);
		}
		kmax = Math.min(kmax, gridMax);
		if (limited && paceLimitFps < 2L * refresh) {
			gridUp = gridWin = gridWinOver = 0;
			return 0; // a limit under twice the refresh rate keeps the ordinary limiter (130 stays 130)
		}
		// What one frame costs: the render thread's own work (fourth longest of the last 32, waits left out) and the
		// GPU's run time. Neither includes the wait for a drawable, which made the old estimate too high to ever start.
		System.arraycopy(gridBusy, 0, gridTmp, 0, 32);
		java.util.Arrays.sort(gridTmp);
		boolean one = skipNow && gpuRun + gpuRun / 8L <= period * 9L / 10L; // lunar-unseen: the GPU draws one a refresh, whatever k is
		long cost = one ? gridTmp[28] : Math.max(gridTmp[28], gpuRun);
		cost += cost / 8L + 200000L;
		gridCost = cost;
		int fit = (int)Math.min(kmax, period * gridBudget / 100L / cost), k = gridK;
		if (k == 0 && gpuRun == 0L && !gpuKeysBad) {
			return 0; // no GPU times yet
		}
		// lunar-async: with the presents on their own thread the game is not held by the display off the grid either, so one
		// per refresh is no longer a step: too slow for two, it runs free (k = 0) and joins at two once that fits. It used to
		// stay at one for 480 to 4800 frames after a step down (in game: 120 fps for 4.5 s and more with 3.6 ms of work a
		// frame, then 312 fps and up). Off the grid it costs nothing to wait that long. frameGridMax=1 still gives one.
		boolean free = kmax >= 2 && apOn();
		if (free && limited && paceLimitFps * 100L > 2L * refresh * 107L) {
			// The grid only has whole multiples of the refresh rate and climbs to them step by step: a limit of 300 read 240.
			// Above two per refresh the game's own limiter gives the number that was asked for.
			gridUp = gridWin = gridWinOver = 0;
			return 0;
		}
		if (free && k < 2) {
			long cpu = gridTmp[16] + gridTmp[16] / 8L + 200000L, gpu = one ? 0L : gpuRun + gpuRun / 8L;
			if (k == 1 || 2L * Math.max(cpu, gpu) > period) {
				gridUp = gridWin = gridWinOver = 0;
				return 0;
			}
			if (++gridUp < (gridDropped ? gridUpNeed : 60)) {
				return 0;
			}
			gridUp = gridWin = gridWinOver = 0;
			gridGrace = 120;
			return 2;
		}
		boolean pinned = k == 0 && fit < 1 && gridTmp[28] + gridTmp[28] / 8L + 200000L <= period;
		if (pinned) {
			// Without the grid the game can lock at one frame per refresh with every frame waiting a whole refresh for
			// its drawable; the GPU run then reads a refresh interval whatever the frame costs. The render thread's
			// work fits, so start anyway, at two per refresh where allowed (in game the lock ended each time the grid
			// ran at two with a lead of 2 ms); on the grid the GPU run is true again and the steps up or down follow.
			fit = 1;
		}
		if (k == 0) {
			// Start once the game has been eligible for a while: at the limit's own number (245 on 120 Hz: 2), without a
			// limit at what the cost allows; one per refresh after the grid had to give up.
			if (fit < 1 || ++gridUp < (gridDropped ? gridUpNeed : 60)) {
				if (fit < 1) {
					gridUp = 0;
				}
				return 0;
			}
			gridUp = gridWin = gridWinOver = 0;
			gridGrace = 120;
			// Display-synced it starts at two at most and goes up on what the game then shows (see the step up below): the
			// cost estimate started it at three at 3600x2200, where only two fit (256 fps on a grid of three, uneven).
			return gridDropped ? 1 : pinned ? Math.min(kmax, 2) : Math.min(paceDispSync ? 2 : 8, limited ? kmax : fit);
		}
		if (k > kmax) {
			gridUp = gridWin = gridWinOver = 0;
			return kmax;
		}
		if (gridWin >= 64) {
			// Down on evidence: more than one frame in ten ran past its step. Be slower to go back up each time.
			// Display-synced also when the grid is not filled: fewer than k - 1/2 frames for each shown one over the window.
			// Late frames have to fill two windows in a row (about a second): one hitch gives a burst of them (in game 14
			// within 64 shown frames after two long frames), a scene that is too heavy gives them all the time.
			gridLateWins = gridWinOver >= 7 ? gridLateWins + 1 : 0;
			boolean down = gridLateWins >= 2 || paceDispSync && 2L * gridWinAll < 64L * (2L * k - 1L);
			gridWin = gridWinOver = 0;
			if (down) {
				gridUp = gridCalm = gridLateWins = 0;
				// At most 4800 frames (40 s at one per refresh) below three per refresh: at 20000 a game that had stepped
				// down a few times (a heavier scene, a resize) showed 120 fps under a 245 limit for minutes after two
				// fitted again, until it was sent to the background and back, which starts the grid afresh. A step above
				// two that did not hold is tried again more rarely (20000 frames, about a minute).
				gridUpNeed = Math.min(gridUpNeed * 2, k >= 3 ? 20000 : 4800);
				gridDropped = true;
				ftGridDrops++;
				return free && k == 2 ? 0 : k - 1;
			}
			// The wait before the next step up doubles with every step down and would otherwise only ever grow: every
			// display sleep costs one step down, so after a few in a long session the game sat at one per refresh for
			// minutes. 150 windows (9600 frames) without a step down halve it again, down to the starting value.
			if (++gridCalm >= 150) {
				gridCalm = 0;
				gridUpNeed = Math.max(480, gridUpNeed / 2);
			}
		}
		// From one frame per refresh the step to two is a trial on the render thread's own work alone. The GPU's run time
		// read at one per refresh does not say what two will cost: the GPU clocks down under the lighter load (measured in
		// game, same view at 3600x2200: 3.4-4.5 ms at one per refresh, 2.9-3.1 ms at two), and in the lock that can hold
		// after the display slept and woke it reads a whole refresh interval (8.0 ms, every frame 2.8 ms in nextDrawable).
		// With the GPU time in the test, a game that had stepped down during a world load, or woken into the lock, stayed
		// at 120 fps with a 245 limit although two per refresh then ran without a late frame (forced live: 240.0 fps, 0 of
		// 1800 steps off, GPU run back at 3.1 ms). The evidence rule above takes a failed trial back, more slowly each time.
		// Above one per refresh the cost has to fit with room to spare, as before.
		boolean up = k == 1 ? kmax >= 2 && 2L * (gridTmp[28] + gridTmp[28] / 8L + 200000L) <= period
				: fit > k && (k + 1L) * cost <= period * 9L / 10L;
		if (paceDispSync) {
			// Display-synced: the typical frame's work (median of the last 32; the fourth longest is a game-tick frame, one
			// in six at 120 fps, and kept the test above failing on and off, so the count never reached the step up: 15 s
			// at one per refresh in a scene that ran two evenly when forced). Above two the GPU's run time has to fit too.
			long cpu = gridTmp[16] + gridTmp[16] / 8L + 200000L;
			if (k == 1) {
				// The render thread's core clocks down too when it idles most of a refresh: the same view took it 1.16 ms a
				// frame at one per refresh and 0.42 ms at two or free running (361 draws), 1.11 and 0.41 ms (216 draws). A
				// frame that reads 4.5 ms here takes well under 4 at two, but was never tried. Two thirds is the careful half
				// of what was measured; the evidence rule above takes a trial that does not hold back.
				cpu = cpu * 2L / 3L;
			}
			up = k < kmax && (k + 1L) * cpu <= period && (k == 1 || one || (k + 1L) * (gpuRun + gpuRun / 8L) <= period * 9L / 10L);
			if (up && k >= 2) {
				// Above two there also has to be room on the clock for one more frame: the time the game idles in a refresh
				// interval now against what a frame takes from start to end, waits for the drawable and the GPU included
				// (median of the last 32). The two tests above passed at 3600x2200 (work 0.5 ms, GPU run 2.1 ms) where a
				// frame takes 3.4 ms on the clock and two leave 1.6 ms idle: on a grid of three the game made 2.1 frames
				// per refresh, 106 of 3592 game-time steps off against 15 of 3592 at two.
				long idle = 0L;
				for (long t : gridIdle) {
					idle += t;
				}
				System.arraycopy(gridWall, 0, gridTmp, 0, 32);
				java.util.Arrays.sort(gridTmp);
				up = idle * k / 32L >= gridTmp[16] + gridTmp[16] / 8L + 300000L;
			}
		}
		if (up) {
			if (++gridUp >= gridUpNeed) { // up one step when the cost has fitted for a while
				gridUp = gridWin = gridWinOver = 0;
				gridGrace = 120; // shown frames before the step is judged: the GPU needs about a second to clock up
				return k + 1;
			}
		} else {
			gridUp = 0;
		}
		return k;
	}

	/**
	 * lunar-clock: when to start the next frame: at the one of the places (base and every period from it) that follows the
	 * last start, one frame for each. The GPU's time does not count here: it slows its clock until a frame takes most of a
	 * refresh (3600x2200: 1.6 ms a frame at 560 fps, 5 to 7.5 ms at 60 to 120), and leaving out a refresh for that made it
	 * slower still (60 fps).
	 */
	static long clockStart(long last, long now, long base, long period) {
		long start = base + Math.floorDiv(last + period / 2L - base + period - 1L, period) * period;
		return now - start > 1000000L ? start + ((now - start - 1000000L + period - 1L) / period) * period : start;
	}

	/** End of present(): holds the next frame until its place on the display's clock. */
	private static void gridWait() {
		long end = System.nanoTime(), period = pacePeriod, v = paceVsync;
		if (gridCpuLast > 0L) {
			gridBusy[gridBusyAt++ & 31] = Math.min(gridCpuLast, 100000000L);
		}
		if ((frameNumber & 15) == 0) {
			try {
				gridFront = Win.isActive();
			} catch (Throwable t) {
				gridFront = true;
			}
		}
		int k = gridPick(period);
		gridK = k;
		if (k == 0 || end - v > 250000000L || v - end > period) {
			gridStart = 0L;
			paceBegan = end;
			return;
		}
		long step = period / k;
		gridWall[gridWallAt & 31] = gridStart != 0L ? Math.min(end - gridStart, 100000000L) : period;
		if (gridStart != 0L && !paceDispSync) {
			gridWin++;
			if (end - gridStart - paceDrawWait > step) {
				ftGridOver++; // this frame took longer than its step
				gridWinOver++;
			}
		}
		System.arraycopy(gridWork, 0, gridTmp2, 0, 16);
		java.util.Arrays.sort(gridTmp2);
		// From the start of the frame that is shown to the display's refresh: its work (second longest of the last 16)
		// and the safety margin plus half a millisecond. Grows at once, shrinks only when clearly too long. The frame
		// has to be handed over before the refresh: a drawable taken after it cannot be drawn into until the refresh
		// after that (measured: 50 refreshes with nothing new in 15 s when the hand-over was moved 1.5 ms later).
		// Two long frames within the last 16 (a chunk load, a collection) are not the frame's work: counted in, they made
		// the lead a whole refresh interval for 16 frames, every place then lay 0.2 ms before a refresh, the drawable is
		// free 0.8 ms after it, so every frame started a millisecond after its place, counted as late, and the grid stepped
		// down to off (in game on a server hub, 1800x1100 without a limit: both step downs in 110 s came right after such a
		// run of 15 and 28 frames; the game then showed 1000 fps for 20000 frames and 120 fps after that). So: at most twice
		// the median plus a millisecond, and display-synced never so long that a place falls before the drawable is free.
		long work = Math.min(gridTmp2[14], 2L * gridTmp2[8] + 1000000L);
		// Display-synced, the frame that is shown usually cannot be handed over when its work is done: both drawables are
		// in use until 0.8 ms after the refresh (in game 89% of the shown frames at two per refresh and 99% at one waited
		// 2.3-3.3 ms in nextDrawable; a hand-over that late is on screen at the same refresh as one 5 ms later). The lead
		// then only made the frame start early, and with the GPU clocked down (its run for the same view 4.0 ms against
		// 1.0 ms) the frame before it, which waits for the shown frame's GPU work, ran 0.5-0.9 ms into that early place:
		// counted as late often enough, the grid left two per refresh after 16 s and showed 120 fps. So the wait itself
		// sets the lead: every 16 shown frames it moves by what their median wait is above or below a millisecond.
		// lunar-early: with the drawable in hand nothing holds the hand-over back, and the wait for it says nothing about the
		// lead (it only pulled the hand-over to where drawables come back, behind the edge): the frame has to be done at the
		// edge, its GPU work included.
		boolean clock = clock(), early = earlyFree && apOn() || clock;
		long edge = edge();
		long want = Math.max(500000L, Math.min(work + (paceGpu || early ? gpuLat : 0L) + paceSafety + 500000L,
				clock ? period : paceDispSync ? Math.max(period / 2L, period - 1500000L) : period));
		boolean late = lateOn && apOn() || clock; // lunar-late
		if (!paceDispSync || early) {
			gridShift = 0L;
		} else if (gridWorkAt - gridShiftAt >= 16) {
			gridShiftAt = gridWorkAt;
			System.arraycopy(gridBlock, 0, gridTmp2, 0, 16);
			java.util.Arrays.sort(gridTmp2);
			long over = gridTmp2[8] - 1000000L;
			if (over > 600000L || over < -600000L) {
				gridShift += late ? Math.max(-2400000L, Math.min(over, 480000L)) : over; // late: no more than the lead moves in 16 frames
			}
		}
		gridShift = Math.max(0L, Math.min(gridShift, want - 500000L)); // the lead stays at half a millisecond or more
		want -= gridShift;
		if (late && !early) {
			// The median: the longest of the last few jumped by milliseconds with other work on the GPU. The start moves in
			// small steps, so the game time between two frames stays a refresh and no place comes twice.
			System.arraycopy(gpuLats, 0, gridTmp2, 0, 8);
			java.util.Arrays.sort(gridTmp2, 0, 8);
			long guard = Math.min(work + gridTmp2[4] - lateAim, period);
			if (want < guard) {
				gridShift = Math.max(0L, gridShift - (guard - want));
				want = guard;
			}
			want = gridLead + Math.max(-30000L, Math.min(want - gridLead, 150000L));
		}
		if (late && !early || want > gridLead + 150000L || want < gridLead - 500000L) {
			gridLead = want;
		}
		long base = v + edge - gridLead;
		long place = Math.floorDiv(end - base + step - 1L, step);
		long start = base + place * step; // the first grid point from now on
		// A frame that ran past a grid point goes at once, in that point's place, rather than idle a whole step: always
		// when the place it passed is the shown one and no frame started in it (a late frame is better than a refresh
		// with nothing new), otherwise when it overran its own step by less than half a step.
		long passed = start - step;
		// Display-synced, a frame in the shown place goes at once only while it can still be handed over around that
		// place's refresh (the drawable for it is not free before then anyway). Later than that it would wait a whole
		// refresh for its drawable, end after the next place too and start "at once" again, every time: the game then
		// began each frame just after the refresh and spent the rest of it blocked (in game after one missed refresh:
		// frames started 0.9 ms after the refresh, 7.5 ms in nextDrawable each, and every one counted as late).
		// Display-synced, a frame that ends just past a place between two shown ones also goes at once whatever its own
		// length: the shown frame ends when its drawable is free, just after the refresh, and with a lead near one step
		// that is just past the next place. Waiting for the place after (the shown one) left out every second in-between
		// frame: three frames in two refreshes at two per refresh, the GPU slowed its clock under the lighter load (4.2 ms
		// a frame against 2.1 ms), two no longer fitted and the grid stepped down to one (in game: 163 and 135 fps where
		// forced two then ran at 238.8 with the GPU back at 2.1 ms).
		// lunar-late: started much after its place it would come a refresh later, with the next one right behind it.
		if (gridStart != 0L && (late ? gridStart < passed - step / 4L && end - passed < 1000000L
				: Math.floorMod(place - 1L, (long)k) == 0L
				? gridStart < passed - step / 4L && (!paceDispSync || end < passed + gridLead - edge)
				: (paceDispSync || end - gridStart > step) && end - passed < step / 2L
						// With a limit, one frame per place: a short frame that started in the passed place ends before half
						// the step too, and each one after it started at once as well (a limit of 240 gave 530 to 630 fps).
						&& (paceLimitFrame != frameNumber - 1 || gridStart < passed - step / 4L))) {
			start = end;
			place--;
		}
		if (clock) {
			start = clockStart(gridStart, end, base, period);
			if (gridStart == 0L) {
				start += 2L * period; // see clockOn: whatever is queued is shown meanwhile
			}
			for (long left; (left = start - System.nanoTime()) > 60000L;) { // no spinning: a tenth of a millisecond late is no harm
				java.util.concurrent.locks.LockSupport.parkNanos(left - 50000L);
				if (Thread.currentThread().isInterrupted()) {
					break;
				}
			}
		}
		while (start - System.nanoTime() > 1500000L) {
			try {
				Thread.sleep(1);
			} catch (InterruptedException e) {
				break;
			}
		}
		while (start - System.nanoTime() > 0L) {
			Thread.yield();
		}
		long now = System.nanoTime();
		ftSlept += now - end;
		gridIdle[gridWallAt++ & 31] = now - end;
		gridStart = paceBegan = now;
		// Every k-th place starts gridLead before the display's refresh: that frame is shown. Never two within half a
		// refresh interval (the grid moves when gridLead changes).
		gridShow = Math.floorMod(place, (long)k) == 0L && now - gridShownAt > period / 2L;
		if (gridShow) {
			gridShownAt = now;
			if (paceDispSync) {
				// Display-synced, the evidence for a step down is the shown frame alone: it started more than a millisecond
				// after its place (the frame before it ran into it), so its game time is off and its hand-over may miss
				// the refresh. A frame that only fills the step between two shown ones may run long: the shown frame
				// waits for its drawable until the refresh anyway. With every frame's length counted, automatic mode left
				// two per refresh within seconds of reaching it (119.6 fps over 15 s where forced two ran at 238.8).
				boolean behind = now - (base + place * step) > 1000000L;
				if (behind) {
					ftGridOver++;
				}
				if (gridGrace > 0) {
					gridGrace--; // just started or stepped up: see gridPick
				} else {
					if (gridWin++ == 0) {
						gridWinAll = 0;
					}
					if (behind) {
						gridWinOver++;
					}
				}
			}
		}
		gridWinAll++;
		ftGrid++;
	}

	/** Refresh rate and clock of the display the window is on, every two seconds. */
	private static void paceScreenRead(long now) {
		if (presentInterval == 0L || now - presentIntervalReadAt > 2000000000L) {
			presentIntervalReadAt = now;
			long fps = 0L;
			try {
				long screen = send(cls("NSScreen"), "mainScreen");
				fps = screen == 0L ? 0L : send(screen, "maximumFramesPerSecond");
				paceSetup(screen);
			} catch (Throwable t) {
				fps = 0L;
				paceSync = -1;
			}
			if (fps < 24L || fps > 1000L) {
				fps = 60L;
			}
			presentInterval = 1005000000L / fps; // half a percent slower than the display, so no frame ever queues
			pacePeriod = 1000000000L / fps;
		}
	}

	private static boolean presentDue(long now) {
		if (vsync || !PRESENT_PACING) {
			if (clock() || beat() || ftData != null) {
				paceScreenRead(now);
				if (paceSync == 1) {
					try {
						paceRefresh(now);
					} catch (Throwable t) {
						paceSync = -1;
					}
				}
			}
			return true;
		}
		paceScreenRead(now);
		if (paceWorkStart != 0L) {
			paceWork[paceWorkAt++ & 15] = now - paceWorkStart; // how long this frame's work took after the limiter let it go
			paceWorkStart = 0L;
		}
		paceGap2 = paceGap1;
		paceGap1 = paceGap0;
		// Without the previous frame's wait in nextDrawable. Counted in, the game could lock at one frame per refresh:
		// a frame handed over just after a refresh makes the next nextDrawable block until the following refresh, the
		// gap then read a whole refresh interval, "a newer frame would not be ready in time" held for every frame, and
		// each one was again handed over just after the refresh (measured: 120 fps with a 245 limit and without one,
		// nextDrawable 90% of the time, until the hand-over was moved by hand).
		paceGap0 = Math.max(0L, now - paceLastFrame - paceDrawWait);
		paceLastFrame = now;
		if (paceSync == 1) {
			try {
				int due = paceDue(now);
				if (due >= 0) {
					return due == 1;
				}
			} catch (Throwable t) {
				paceSync = -1;
			}
		}
		if (now < presentDueAt) {
			return false;
		}
		// A fixed schedule keeps the shown rate at the refresh rate whatever the game's own frame rate is.
		presentDueAt = now - presentDueAt > presentInterval ? now + presentInterval : presentDueAt + presentInterval;
		ftUnsynced++;
		return true;
	}

	private static final int DUMP_FRAME = Integer.getInteger("graft.dumpFrame", -1);
	private static int frameNumber, dumpIndex, lastPassFb;

	/** Dev: saves every color target of the pass that just ended (frame graft.dumpFrame) to /tmp/graft-dump. */
	private static void dumpPass() {
		long[] tex = passColor.clone();
		int[] fmt = encFormats.clone();
		int n = encColors, pass = dumpIndex++;
		String prog = Programs.current != null ? String.valueOf(Programs.current.id) : "fixed";
		for (int k = 0; k < n; k++) {
			if (tex[k] == 0L || fmt[k] == 0) {
				continue;
			}
			int w = (int)send(tex[k], "width"), h = (int)send(tex[k], "height"), bpp = fmt[k] == 115 || fmt[k] == 110 ? 8 : fmt[k] == 125 ? 16 : 4;
			long len = (long)w * h * bpp;
			long buf = objc_msgSend(device, sel("newBufferWithLength:options:"), len, 0L);
			Objc.texToBuf(blit(), tex[k], 0, 0, 0, w, h, buf, 0, (long)w * bpp, len);
			finish();
			ByteBuffer px = Objc.view(send(buf, "contents"), len);
			java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
			for (int y = 0; y < h; y++) {
				for (int x = 0; x < w; x++) {
					int i = (y * w + x) * bpp;
					float r, g, b;
					switch (fmt[k]) {
						case 115: r = half(px.getShort(i)); g = half(px.getShort(i + 2)); b = half(px.getShort(i + 4)); break;
						case 125: r = px.getFloat(i); g = px.getFloat(i + 4); b = px.getFloat(i + 8); break;
						case 110: r = (px.getShort(i) & 0xFFFF) / 65535f; g = (px.getShort(i + 2) & 0xFFFF) / 65535f; b = (px.getShort(i + 4) & 0xFFFF) / 65535f; break;
						case 92: { int v = px.getInt(i); r = f11(v & 0x7FF); g = f11(v >>> 11 & 0x7FF); b = f10(v >>> 22); break; }
						case BGRA8: r = (px.get(i + 2) & 255) / 255f; g = (px.get(i + 1) & 255) / 255f; b = (px.get(i) & 255) / 255f; break;
						default: r = (px.get(i) & 255) / 255f; g = (px.get(i + 1) & 255) / 255f; b = (px.get(i + 2) & 255) / 255f;
					}
					img.setRGB(x, h - 1 - y, clamp8(r) << 16 | clamp8(g) << 8 | clamp8(b));
				}
			}
			try {
				java.io.File dir = new java.io.File("/tmp/graft-dump");
				dir.mkdirs();
				javax.imageio.ImageIO.write(img, "png", new java.io.File(dir, String.format("%03d_p%s_c%d_f%d.png", pass, prog, k, fmt[k])));
			} catch (java.io.IOException e) {
				LOG.warn("dump failed", e);
			}
			send(buf, "release");
		}
	}

	private static int clamp8(float v) {
		return Math.max(0, Math.min(255, (int)(v * 255)));
	}

	private static float half(short h) {
		int e = h >> 10 & 31, m = h & 1023, sgn = h >> 15 & 1;
		float v = e == 0 ? m / 1024f / 16384f : e == 31 ? Float.POSITIVE_INFINITY : (1 + m / 1024f) * (float)Math.pow(2, e - 15);
		return sgn != 0 ? -v : v;
	}

	private static float f11(int v) {
		int e = v >> 6, m = v & 63;
		return e == 0 ? m / 64f / 16384f : (1 + m / 64f) * (float)Math.pow(2, e - 15);
	}

	private static float f10(int v) {
		int e = v >> 5, m = v & 31;
		return e == 0 ? m / 32f / 16384f : (1 + m / 32f) * (float)Math.pow(2, e - 15);
	}

	// lunar-blend: frame blending. A window shows one frame per display refresh, so with the game running faster than
	// the display the frames in between were rendered and thrown away. With frameBlend=true in config/graft.properties
	// (or -Dgraft.frameBlend=true) every finished frame is averaged into a second texture (a running mean: frame i is
	// mixed in with weight 1/i) and that average is what goes to the display, so each refresh shows all the frames
	// rendered since the last one. At or below the refresh rate there is one frame per refresh and nothing is blended.
	// The weight is the pass's blend colour, so no shader constants are needed; the copy reads texels by position, so
	// the average stays in the same row order as the frame and the ordinary present pass shows it.
	static boolean blendOn = "true".equals(System.getProperty("graft.frameBlend"));
	private static long blendPipe, blendTex;
	private static int blendW, blendH, blendCount, blendFailed;
	static int ftBlended;
	private static final String BLEND_SRC = "#include <metal_stdlib>\nusing namespace metal;\n"
		+ "struct GbOut { float4 pos [[position]]; };\n"
		+ "vertex GbOut gbvert(uint vid [[vertex_id]]) { float2 p = float2((vid << 1) & 2, vid & 2); GbOut o; "
		+ "o.pos = float4(p * 2.0 - 1.0, 0.0, 1.0); return o; }\n"
		+ "fragment float4 gbfrag(GbOut in [[stage_in]], texture2d<float> t [[texture(0)]]) { "
		+ "return float4(t.read(uint2(in.pos.xy)).rgb, 1.0); }\n";

	/** Mixes the finished frame into the running average; returns the texture to show (the frame itself if alone). */
	private static long blendFrame(boolean due) {
		if (!blendOn || vsync || !PRESENT_PACING || blendFailed != 0) {
			blendCount = 0;
			return picture();
		}
		int n = ++blendCount;
		if (due) {
			blendCount = 0;
			if (n == 1) {
				return picture(); // the only frame since the last refresh
			}
		}
		try {
			if (blendTex == 0L || blendW != defW || blendH != defH) {
				if (blendTex != 0L) {
					send(blendTex, "release");
				}
				blendTex = newTexture(defW, defH, 1, BGRA8);
				blendW = defW;
				blendH = defH;
				n = 1; // the old average was another size
			}
			blendInto(blendTex, n);
			return blendTex;
		} catch (Throwable t) {
			blendFailed = 1;
			LOG.warn("Graft: frame blending switched off", t);
			return picture();
		}
	}

	/** Draws a texture of the target's size texel by texel, mixed in with the blend colour as its weight or replacing what is there. */
	private static long copyPipeline(long mask, long depth, boolean mix) {
		ByteBuffer err = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
		long lib = objc_msgSend(device, sel("newLibraryWithSource:options:error:"), nsString(BLEND_SRC), 0L, Objc.address(err));
		if (lib == 0L) {
			throw new IllegalStateException("blend shader: " + string(send(err.getLong(0), "localizedDescription")));
		}
		long pd = send(send(cls("MTLRenderPipelineDescriptor"), "alloc"), "init");
		send(pd, "setVertexFunction:", send(lib, "newFunctionWithName:", nsString("gbvert")));
		send(pd, "setFragmentFunction:", send(lib, "newFunctionWithName:", nsString("gbfrag")));
		long ca = attachment(pd);
		send(ca, "setPixelFormat:", BGRA8);
		send(ca, "setWriteMask:", mask);
		if (mix) {
			send(ca, "setBlendingEnabled:", 1L);
			send(ca, "setSourceRGBBlendFactor:", 11L); // blend colour
			send(ca, "setDestinationRGBBlendFactor:", 12L); // one minus blend colour
			send(ca, "setSourceAlphaBlendFactor:", 1L);
			send(ca, "setDestinationAlphaBlendFactor:", 0L);
		}
		if (depth != 0L) {
			send(pd, "setDepthAttachmentPixelFormat:", depth);
		}
		return newPipeline(pd);
	}

	/** Mixes the finished frame into this texture as its n-th frame (weight 1/n; the first replaces what was there). */
	private static void blendInto(long target, int n) {
		if (blendPipe == 0L) {
			blendPipe = copyPipeline(15L, 0, true);
			if (blendPipe == 0L) {
				throw new IllegalStateException("blend pipeline");
			}
		}
		long rpd = send(cls("MTLRenderPassDescriptor"), "renderPassDescriptor");
		long ca = attachment(rpd);
		send(ca, "setTexture:", target);
		send(ca, "setLoadAction:", n == 1 ? 0L : 1L); // the first frame replaces the average, later ones mix into it
		send(ca, "setStoreAction:", 1L);
		long e = send(cmd, "renderCommandEncoderWithDescriptor:", rpd);
		objc_msgSend(e, S_RENDER_PIPELINE, blendPipe);
		float w = 1f / Math.min(n, 16);
		objc_msgSend(e, sel("setBlendColorRed:green:blue:alpha:"), w, w, w); // alpha is not used by the blend factors
		objc_msgSend(e, S_FTEX, picture(), 0L);
		objc_msgSend(e, S_DRAW, 3L, 0L, 3L);
		send(e, "endEncoding");
		if (n > 1) {
			ftBlended++;
		}
	}

	// lunar-async: presents on a thread of their own. nextDrawable blocks until the display has let go of a drawable, just
	// after a refresh, and the render thread sat in it: with display-synced presents 32% of its time at two frames per
	// refresh (3600x2200), 19% free running, 76% when the hand-over had slipped behind the refresh; and 45-85% of the time
	// in the slowest 1% of the frames. Now the render thread draws the frame to show (the running average with
	// frameBlend) into one of three textures, signals an event at the end of the frame's command buffer, commits and goes
	// on. The present thread waits for the drawable, draws the newest finished texture into it and presents, on a command
	// queue of its own so that it does not wait behind the next frame. Which frame is shown, and when it is handed over,
	// is decided as before (presentDue, the grid); a frame the display had no drawable for before the next one came is
	// replaced by that one. With vsync on, or presentSync=false, presents stay on the render thread. asyncPresent in
	// config/graft.properties (re-read live), -Dgraft.asyncPresent.
	static boolean paceAsync = !"false".equals(System.getProperty("graft.asyncPresent"));
	private static final Object AP = new Object(), AP_LAYER = new Object(); // the slots; held from nextDrawable to the present's commit
	private static final long[] apTex = new long[3], apVal = new long[3], apTag = new long[3], apUntil = new long[3];
	static int apReady = -1, apReading = -1, apCur = -1; // slot to show next, slot the GPU copies from, slot being filled
	private static int apW, apH;
	private static long apQueue, apEvent, apSerial, apHold;
	static volatile long apBlock; // the present thread's last wait for a drawable
	static volatile boolean apFailed;
	private static Thread apThread;
	private static long apHeld; // lunar-early: the drawable the present thread has taken ahead, retained; that thread only
	private static int apHeldW, apHeldH;
	private static volatile long apPubAt; // when the newest frame became ready
	static int ftReplaced;

	private static boolean apOn() {
		return paceAsync && paceDispSync && !vsync && PRESENT_PACING && !paceSplit && !apFailed;
	}

	// lunar-lend: the picture of a frame to show is the game's own framebuffer texture (see windowCopy), and drawing it into
	// a slot was a full-screen pass for nothing but to keep it: 0.17 ms at 3600x2200, once per refresh. So the slot takes the
	// texture itself and the framebuffer gets the slot's old one, but only once something writes to it: until then it still
	// reads the picture. The game starts every frame with a clear, and then nothing needs to be copied at all; own() is
	// called before every other write and copies first. One texture at a time. Not with frameBlend, which mixes in the slot.
	// -Dgraft.lendFrame=false.
	private static final boolean LEND = !"false".equals(System.getProperty("graft.lendFrame"));
	private static Tex winOwner, lentTex; // the texture winTex belongs to; the one whose Metal texture a slot has too
	private static long lentMtl, lentSpare; // what it had when it was lent; what it gets
	static int ftLent, ftLentCopies;

	/** Gives the window's picture to the slot being filled. False = not possible, it has to be drawn. */
	private static boolean lend() {
		if (lentTex != null && apTex[apCur] == lentMtl) { // this slot has been shown and is still the framebuffer's texture
			if (winTex == lentMtl) {
				return true; // the same picture again: it is in there
			}
			own(lentTex, false);
		}
		Tex t = winOwner;
		if (!LEND || winTex == 0L || t == null || t.mtl != winTex || t.levels != 1 || t.format != BGRA8 || t.w != defW || t.h != defH) {
			return false;
		}
		if (lentTex != null) {
			if (lentTex == t) {
				return false; // nothing has been drawn since: a slot has this very texture already
			}
			own(lentTex, false);
		}
		lentSpare = apTex[apCur] != 0L ? apTex[apCur] : newTexture(defW, defH, 1, BGRA8);
		if (lentSpare == 0L) {
			return false;
		}
		lentTex = t;
		lentMtl = t.mtl;
		apTex[apCur] = send(t.mtl, "retain");
		ftLent++;
		return true;
	}

	/** Before this texture is written to: if a slot has it, it gets another; cleared = nothing of what is in it is needed. */
	private static void own(Tex t, boolean cleared) {
		if (t == null || t != lentTex) {
			return;
		}
		lentTex = null;
		if (!cleared) {
			// In a command buffer of its own, before the open one: the picture is finished, and no open pass is disturbed.
			long cb = send(queue, "commandBuffer"), b = send(cb, "blitCommandEncoder");
			Objc.texToTex(b, t.mtl, 0, 0, t.w, t.h, lentSpare, 0, 0, 0);
			send(b, "endEncoding");
			send(cb, "commit");
			ftLentCopies++;
		}
		send(t.mtl, "release");
		t.mtl = lentSpare;
		lentSpare = 0L;
		dirty |= D_TEX;
	}

	/** own() for what the draw framebuffer draws into. */
	private static void ownTargets(boolean cleared) {
		if (lentTex == null || drawFb == 0) {
			return;
		}
		Fbo f = fbos.get(drawFb);
		for (int k = 0; f != null && k < f.draw.length && k < 8; k++) {
			if (f.draw[k] >= 0) {
				own(textures.get(f.color[f.draw[k]]), cleared);
			}
		}
	}

	/** This texture gets new memory or goes away: the one that waited for it is not needed. */
	private static void unlend(Tex t) {
		if (t != null && t == lentTex) {
			lentTex = null;
			send(lentSpare, "release");
			lentSpare = 0L;
		}
	}

	/** A slot neither waiting to be shown nor being read; there always is one while none is being filled. */
	static int apFree() {
		synchronized (AP) {
			for (int i = 0; i < 3; i++) {
				if (i != apReady && i != apReading) {
					return i;
				}
			}
		}
		throw new IllegalStateException("no free slot");
	}

	/** Render thread, before the commit: draws the frame into the slot being filled. False = not available, present as before. */
	private static boolean apFrame(boolean due) {
		try {
			boolean mix = blendOn && blendFailed == 0;
			if (!due && !mix) {
				return true; // dropped
			}
			if (apQueue == 0L) {
				apQueue = send(device, "newCommandQueue");
				apEvent = send(device, "newEvent");
				if (apQueue == 0L || apEvent == 0L) {
					throw new IllegalStateException("no command queue or event");
				}
			}
			if (apW != defW || apH != defH) {
				synchronized (AP_LAYER) { // the present thread is not between picking a texture and committing (its command buffer retains it)
					synchronized (AP) {
						apReady = apCur = -1;
						for (int i = 0; i < 3; i++) {
							if (apTex[i] != 0L) {
								send(apTex[i], "release");
								apTex[i] = 0L;
							}
						}
					}
				}
				apW = defW;
				apH = defH;
			}
			if (apCur < 0) {
				apCur = apFree();
				blendCount = 0;
			}
			if (mix && lentTex != null) {
				own(lentTex, false); // frameBlend was switched on: nothing is mixed into a texture the game has
			}
			if (mix || !lend()) {
				if (apTex[apCur] == 0L) {
					apTex[apCur] = newTexture(defW, defH, 1, BGRA8);
				}
				blendInto(apTex[apCur], mix ? ++blendCount : 1);
			}
			if (due) {
				send(cmd, "encodeSignalEvent:value:", apEvent, apVal[apCur] = ++apSerial);
			}
			return true;
		} catch (Throwable t) {
			apFailed = true;
			blendCount = 0;
			LOG.warn("Graft: presents stay on the render thread", t);
			return false;
		}
	}

	/** Render thread, after the commit: the filled slot is the one to show next. */
	static void apPublish(long tag) {
		synchronized (AP) {
			if (apReady >= 0) {
				ftReplaced++;
			}
			apTag[apCur] = tag;
			apUntil[apCur] = apHold;
			apHold = 0L;
			apReady = apCur;
			apCur = -1;
			apPubAt = System.nanoTime();
			if (apThread == null) {
				apThread = new Thread(MGL::apRun, "Graft present"); // a method reference: no new class file
				apThread.setDaemon(true);
				apThread.start();
			}
			AP.notifyAll();
		}
	}

	private static void apRun() {
		boolean raised = false;
		try {
			while (!apFailed) {
				if (earlyFree && apOn()) {
					apTake();
				}
				boolean ready;
				synchronized (AP) {
					if (apReady < 0) {
						AP.wait(apHeld != 0L ? 50L : 0L); // holding a drawable: look now and then whether that is still wanted
					}
					ready = apReady >= 0;
				}
				if (apHeld != 0L && !(earlyFree && apOn())) {
					apDrop(); // vsync on: the render thread needs it
				}
				if (!ready) {
					continue;
				}
				if (raised != prioOn) {
					raised = prioOn;
					prioSet(raised);
				}
				if (!apPresent()) {
					synchronized (AP) {
						AP.wait(5L); // no drawable (window not on screen): the game goes on, the newest frame stays ready
					}
				}
			}
		} catch (Throwable t) {
			apFailed = true;
			LOG.warn("Graft: present thread stopped, presents go back to the render thread", t);
		}
	}

	/** Present thread: waits for the next frame's drawable (lunar-early). Not kept under the lock: a resize needs that. */
	private static void apTake() {
		if (apHeld != 0L) {
			return;
		}
		long p = objc_autoreleasePoolPush();
		try {
			synchronized (AP_LAYER) {
				apHeldW = layerW;
				apHeldH = layerH;
				apHeld = send(layer, "nextDrawable");
				if (apHeld != 0L) {
					send(apHeld, "retain");
				}
			}
		} finally {
			objc_autoreleasePoolPop(p);
		}
	}

	private static void apDrop() {
		send(apHeld, "release");
		apHeld = 0L;
	}

	/** Present thread: shows the newest finished frame in the next drawable. */
	static boolean apPresent() {
		long p = objc_autoreleasePoolPush(), cb = 0L;
		try {
			synchronized (AP_LAYER) {
				long from = System.nanoTime();
				long drawable = 0L;
				if (apHeld != 0L) {
					if (apHeldW == layerW && apHeldH == layerH) {
						drawable = apHeld;
						send(drawable, "autorelease");
						apHeld = 0L;
						from = Math.min(from, apPubAt); // the frame waited only if it was ready before the drawable was
					} else {
						apDrop();
					}
				}
				if (drawable == 0L) {
					drawable = send(layer, "nextDrawable");
				}
				apBlock = System.nanoTime() - from;
				if (drawable == 0L) {
					return false;
				}
				int s;
				long until;
				synchronized (AP) {
					s = apReading = apReady;
					apReady = -1;
					until = s < 0 ? 0L : apUntil[s];
				}
				if (s < 0) {
					return true; // a resize took it back
				}
				while (System.nanoTime() < until) {
					Thread.yield(); // see paceDue: handed over once the moment around the refresh is past
				}
				cb = send(send(apQueue, "commandBuffer"), "retain");
				send(cb, "encodeWaitForEvent:value:", apEvent, apVal[s]);
				presentPass(cb, drawable, apTex[s]);
				if (apTag[s] >= 0L) {
					Pt.mark(drawable, apTag[s]);
				}
				send(cb, "presentDrawable:", drawable);
				send(cb, "commit");
			}
			send(cb, "waitUntilCompleted"); // the slot can be drawn into again
			return true;
		} finally {
			synchronized (AP) {
				apReading = -1;
			}
			if (cb != 0L) {
				send(cb, "release");
			}
			objc_autoreleasePoolPop(p);
		}
	}

	/** Draws this texture over the whole drawable (flipped: render targets keep GL's row order). */
	private static void presentPass(long cb, long drawable, long shown) {
		long rpd = send(cls("MTLRenderPassDescriptor"), "renderPassDescriptor");
		long ca = attachment(rpd);
		send(ca, "setTexture:", send(drawable, "texture"));
		send(ca, "setLoadAction:", 0L);
		send(ca, "setStoreAction:", 1L);
		long e = send(cb, "renderCommandEncoderWithDescriptor:", rpd);
		objc_msgSend(e, S_RENDER_PIPELINE, presentPipe);
		objc_msgSend(e, S_FTEX, shown, 0L);
		objc_msgSend(e, S_DRAW, 3L, 0L, 3L);
		send(e, "endEncoding");
	}

	// lunar-prio: renderPriority=true in config/graft.properties puts the render thread and the present thread at a fixed
	// priority of 45, above the game's other threads. HotSpot ignores Thread.setPriority on macOS: every Java thread, the
	// chunk builders and the collector included, runs at 31. Measured outside the game with 14 busy threads: slowest 1% of
	// 0.7 ms pieces of work 2.6 -> 0.9 ms and 3.9 -> 1.7 ms, but the median 8-25% longer; without load no difference.
	// Off unless asked for: whether the median matters in the game has to be measured there.
	static boolean prioOn = "true".equals(System.getProperty("graft.renderPriority"));
	private static boolean prioIs;

	private static void prioSet(boolean on) {
		try {
			if (!Objc.threadPriority(on ? 45 : 0)) {
				LOG.warn("Graft: thread priority not changed");
			}
		} catch (Throwable t) {
			LOG.warn("Graft: no thread priority: {}", t.toString());
		}
	}

	/**
	 * lunar-glass: the picture of the bound framebuffer with everything drawn so far in it, for a pass outside the GL state:
	 * {texture, pixel format, width, height, viewport x, y, width, height}. The render pass is ended, the next GL draw
	 * starts a new one and sends its whole state again. False = nothing there to draw on.
	 */
	static boolean target(long[] out) {
		flushBatch();
		flushWindow();
		long t = 0L;
		int format = BGRA8;
		if (drawFb == 0) {
			t = fbColor(0); // with a held clear applied
		} else {
			Fbo f = fbos.get(drawFb);
			Tex c = f == null || f.draw.length == 0 || f.draw[0] < 0 ? null : textures.get(f.color[f.draw[0]]);
			if (c != null) {
				own(c, false); // lunar-lend
				t = c.mtl;
				format = c.format;
			}
		}
		endEncoders();
		if (t == 0L) {
			return false;
		}
		out[0] = t;
		out[1] = format;
		out[2] = send(t, "width");
		out[3] = send(t, "height");
		out[4] = vx;
		out[5] = vy;
		out[6] = vw;
		out[7] = vh;
		return true;
	}

	static void present() {
		flushBatch();
		if (layer == 0L) {
			return;
		}
		syncDefault();
		passCmd();
		if (heldWindow != 0 && winTex == 0L) {
			applyClear(0); // cleared and nothing drawn into it since
		}
		endEncoders();
		long ftT0 = System.nanoTime(); // lunar-perf: frame-time recorder (three clock reads a frame)
		if (prioIs != prioOn) { // lunar-prio
			prioIs = prioOn;
			prioSet(prioIs);
		}
		boolean free = free(); // lunar-free
		if (free != freeIs) {
			freeIs = free;
			beatRefresh = 0L;
			layerMode();
			fetchSet(free);
		}
		boolean async = apOn() && !free; // lunar-async: the present thread takes the drawable
		boolean due = presentDue(ftT0); // lunar-perf: see presentDue
		if (free && due && !fetchTake()) {
			due = false; // no drawable is back yet: this picture goes on into the next one
			ftFreeNone++;
		}
		boolean mix = blendOn && blendFailed == 0;
		boolean unseen = skipNow && async && !due && !mix && !cmdOther && cmdColor != 0L && heldCbs < HELD; // lunar-unseen
		skipNow = skipOn && async && !mix; // the next frame's
		async = async && apFrame(due);
		unseen &= async; // not when the present thread has just been given up
		if (!async && apCur >= 0) { // switched off with a slot half filled: neither average goes on from there
			apCur = -1;
			blendCount = 0;
		}
		boolean handed = async && due;
		long shown = async ? 0L : blendFrame(due); // lunar-blend
		due &= !async;
		long early = ndWait; // lunar-early
		ndWait = 0L;
		if (!vsync && !free) {
			dropDrawable(); // vsync has been switched off: the present thread needs it
		}
		long ndFrom = due ? System.nanoTime() : 0L;
		long drawable = due ? drawable() : 0L;
		long ftT1 = System.nanoTime(); // lunar-perf
		paceDrawWait = due ? ftT1 - ndFrom : 0L; // lunar-pace: time blocked for a drawable is not the frame's work
		boolean split = drawable != 0L && paceSplit; // lunar-pace: the present in a command buffer of its own
		long pc = cmd;
		if (split) {
			send(cmd, "commit");
			pc = send(send(queue, "commandBuffer"), "retain");
		}
		if (drawable != 0L) {
			ftPresented++; // lunar-perf
			presentPass(pc, drawable, shown);
			if (ftData != null) {
				Pt.mark(drawable, (long)ftFiles << 32 | ftCount); // lunar-pace: when it really appears on screen
			}
			if (beatRefresh != 0L && (free || beat())) {
				Beat.watch0(drawable, beatSeq); // lunar-beat
			}
			send(pc, "presentDrawable:", drawable);
		}
		dropWindow(); // the command buffer keeps what it uses
		if (heldOld || !unseen) {
			sendHeld();
		}
		if (unseen) {
			hold(cmd, cmdColor, cmdDepth);
			heldOld = heldLast = true;
			cmd = 0L;
		} else {
			send(pc, "commit");
		}
		long ftT2 = System.nanoTime(); // lunar-perf
		int ftRow = ftData != null ? ftCount : -1;
		if (handed) { // lunar-async
			ftPresented++;
			apPublish(ftRow < 0 ? -1L : (long)ftFiles << 32 | ftRow);
		}
		if (split) {
			splitTrack(pc, ftT2, ftRow);
		}
		if ((drawable != 0L || handed) && gridStart != 0L) {
			// lunar-pace: the shown frame's work, for gridWait. Without the wait in nextDrawable: counted in, one blocked
			// call made the lead a whole refresh interval, the hand-over then came after the refresh, where nextDrawable
			// blocks every time, and the game stayed at one frame per refresh (measured: 120 fps, nextDrawable 90%).
			gridBlock[gridWorkAt & 15] = handed ? apBlock : paceDrawWait;
			gridWork[gridWorkAt++ & 15] = ftT2 - gridStart - paceDrawWait;
		}
		long gridFrom = gridStart != 0L ? gridStart : paceBegan; // lunar-pace: this frame's own work, for gridPick
		gridCpuLast = gridFrom == 0L ? 0L : ftT0 - gridFrom + (ftT2 - ftT1);
		ftFlags = (drawable != 0L || handed ? 1 : 0) | (due && drawable == 0L ? 2 : 0) | (split ? 4 : 0) | (gridStart != 0L ? gridK << 8 : 0);
		frameCmd[frame] = cmd;
		frameCommit[frame] = ftT2;
		frameShown[frame] = (drawable != 0L || handed) && !split;
		frameRow[frame] = ftRow;
		frameFile[frame] = ftFiles;
		beatCommit = ftT2; // lunar-beat
		beatTicked = ftUploads >= 4; // the animated textures, once a tick
		cmd = 0L;
		nextSlot();
		for (int i = 0; i < 4; i++) {
			splitDone(i, false);
		}
		ArrayList<Ring> ftRings = rings[frame]; // lunar-perf: indexed loop, the for-each allocated an Iterator every frame
		for (int i = 0, n = ftRings.size(); i < n; i++) {
			ftRings.get(i).used = 0;
		}
		ringIdx = 0;
		partRings[frame].used = 0;
		if (poolThread == Thread.currentThread()) {
			objc_autoreleasePoolPop(pool);
		} else { // another thread initialized this class: its pool is left alone
			LOG.warn("Graft: the renderer was started by another thread than {}", Thread.currentThread().getName());
			poolThread = Thread.currentThread();
		}
		pool = objc_autoreleasePoolPush();
		frameNumber++;
		trFrame(); // lunar-trace
		ftFrame(ftT0, ftT1 + early, ftT2); // lunar-perf
		beatApply(); // lunar-beat
		takeDrawable(); // lunar-early
		boolean beat = beat();
		if (free && drawable != 0L) {
			fetchNext();
		}
		if (!beat && !freeIs) {
			beatRefresh = 0L;
		}
		if (!(beat ? beatWait() : freeIs && freeWait(drawable != 0L))) {
			gridWait(); // lunar-pace
		}
	}

	// ---------------------------------------------------------------- GL state

	private static final class State {
		boolean blend, alphaTest, depthTest, cull, fog, lighting, light0, light1, polyOffset, scissorTest;
		boolean[] tex2d = new boolean[UNITS];
		int srcRgb = 1, dstRgb = 0, srcA = 1, dstA = 0, blendEq = 0x8006, colorMask = 15;
		int alphaFunc = 0x207, depthFunc = 0x201, cullFace = 0x405, fogMode = 0x800;
		boolean depthMask = true;
		float alphaRef, polyFactor, polyUnits, fogStart, fogEnd = 1, fogDensity = 1, pointSize = 1;
		float[] fogColor = new float[4], l0dir = {0, 0, 1, 0}, l1dir = {0, 0, 1, 0}, l0diff = {1, 1, 1, 1}, l1diff = new float[4],
			l0amb = new float[4], l1amb = new float[4], modelAmb = {0.2f, 0.2f, 0.2f, 1};
		int[] env = {0x2100, 0x2100, 0x2100, 0x2100}, comb = {0x2100, 0x2100, 0x2100, 0x2100};
		float[][] envColor = new float[UNITS][4];
		// lunar-compat: capabilities MGL does not act on (color material, normalize, rescale normal, texgen, line smooth, ...)
		// are still remembered here, so glIsEnabled answers what glEnable/glDisable last set and glPushAttrib/glPopAttrib
		// covers them like the flags above. GL_DITHER and GL_MULTISAMPLE start enabled, as in OpenGL. No rendering effect.
		int[] otherCaps = {0xBD0, 0x809D, 0, 0, 0, 0, 0, 0};
		int otherCount = 2;

		boolean other(int cap) {
			for (int i = 0; i < otherCount; i++) {
				if (otherCaps[i] == cap) {
					return true;
				}
			}
			return false;
		}

		void setOther(int cap, boolean on) {
			for (int i = 0; i < otherCount; i++) {
				if (otherCaps[i] == cap) {
					if (!on) {
						otherCaps[i] = otherCaps[--otherCount];
					}
					return;
				}
			}
			if (on) {
				if (otherCount == otherCaps.length) {
					otherCaps = java.util.Arrays.copyOf(otherCaps, otherCount * 2);
				}
				otherCaps[otherCount++] = cap;
			}
		}

		/** All of this state into s (a State from an earlier glPopAttrib). */
		State copyTo(State s) {
			if (s.otherCaps.length != otherCaps.length) { // lunar-compat
				s.otherCaps = new int[otherCaps.length];
			}
			System.arraycopy(otherCaps, 0, s.otherCaps, 0, otherCaps.length);
			s.otherCount = otherCount;
			s.blend = blend; s.alphaTest = alphaTest; s.depthTest = depthTest; s.cull = cull; s.fog = fog;
			s.lighting = lighting; s.light0 = light0; s.light1 = light1; s.polyOffset = polyOffset; s.scissorTest = scissorTest;
			s.srcRgb = srcRgb; s.dstRgb = dstRgb; s.srcA = srcA; s.dstA = dstA; s.blendEq = blendEq; s.colorMask = colorMask;
			s.alphaFunc = alphaFunc; s.depthFunc = depthFunc; s.cullFace = cullFace; s.fogMode = fogMode; s.depthMask = depthMask;
			s.alphaRef = alphaRef; s.polyFactor = polyFactor; s.polyUnits = polyUnits;
			s.fogStart = fogStart; s.fogEnd = fogEnd; s.fogDensity = fogDensity; s.pointSize = pointSize;
			for (int i = 0; i < 4; i++) {
				s.fogColor[i] = fogColor[i]; s.l0dir[i] = l0dir[i]; s.l1dir[i] = l1dir[i]; s.l0diff[i] = l0diff[i];
				s.l1diff[i] = l1diff[i]; s.l0amb[i] = l0amb[i]; s.l1amb[i] = l1amb[i]; s.modelAmb[i] = modelAmb[i];
			}
			for (int u = 0; u < UNITS; u++) {
				s.tex2d[u] = tex2d[u]; s.env[u] = env[u]; s.comb[u] = comb[u];
				System.arraycopy(envColor[u], 0, s.envColor[u], 0, 4);
			}
			return s;
		}
	}

	private static State st = new State();
	private static final ArrayList<State> attribStack = new ArrayList<State>(), attribFree = new ArrayList<State>();
	private static int unit, clientUnit;

	/** The active unit for fixed-function state (units above 3 only bind textures for shader programs). */
	private static int fx() {
		return Math.min(unit, UNITS - 1);
	}
	private static final int UNITS = 4, BIND_UNITS = 24; // fixed-function units / texture binding units (shader packs: 0-15, colortex8-15 on 16-23)
	private static final int[] bound = new int[BIND_UNITS];
	private static final float[] color = {1, 1, 1, 1}, normal = {0, 0, 1}, tc0 = new float[2], tc1 = new float[2];
	private static int vx, vy, vw = 1, vh = 1, sx, sy, sw, sh;
	private static double clearR, clearG, clearB, clearA;
	private static double clearDepth = 1.0;

	// ---------------------------------------------------------------- matrices (column-major)

	private static final float[][] mvStack = new float[64][16], prStack = new float[16][16];
	private static final float[][][] texStack = new float[UNITS][16][16];
	private static int mvTop, prTop;
	private static final int[] texTop = new int[UNITS];
	private static int matrixMode = 0x1700;

	static {
		identity(mvStack[0]);
		identity(prStack[0]);
		identity(texStack[0][0]);
		for (int u = 1; u < UNITS; u++) {
			identity(texStack[u][0]);
		}
	}

	private static void identity(float[] m) {
		for (int i = 0; i < 16; i++) {
			m[i] = i % 5 == 0 ? 1 : 0;
		}
	}

	/** The current matrix, to be changed. */
	private static float[] mat() {
		dirty |= matrixMode == 0x1701 || matrixMode == 0x1702 ? D_PT : D_XF;
		switch (matrixMode) {
			case 0x1701: return prStack[prTop];
			case 0x1702: return texStack[fx()][texTop[fx()]];
			default: return mvStack[mvTop];
		}
	}

	private static final float[] tmp = new float[16], tmp2 = new float[16];

	/** m = a * b */
	private static void mul(float[] m, float[] a, float[] b) {
		for (int c = 0; c < 4; c++) {
			for (int r = 0; r < 4; r++) {
				tmp[c * 4 + r] = a[r] * b[c * 4] + a[4 + r] * b[c * 4 + 1] + a[8 + r] * b[c * 4 + 2] + a[12 + r] * b[c * 4 + 3];
			}
		}
		System.arraycopy(tmp, 0, m, 0, 16);
	}

	private static void multCur(float[] b) {
		float[] m = mat();
		mul(m, m, b);
	}

	// ---------------------------------------------------------------- dirty state and small maps

	// lunar-cpu: what prepare() has to look at again. A setter only marks its group; prepare() then compares the group's
	// values with what the encoder already has and sends the differences. A new encoder, glPopAttrib and a switch between
	// fixed function and a program mark everything.
	private static final int D_XF = 1, D_VS = 2, D_FS = 4, D_TEX = 8, D_PIPE = 16, D_DYN = 32, D_CONST = 64, D_PT = 128, D_ALL = 255;
	private static int dirty = D_ALL;

	/** int -> object, open addressing, no boxing (GL names; Lunar's buffer names run into the millions). */
	static final class IntMap<V> {
		private int[] keys = new int[64];
		private Object[] vals = new Object[64];
		private int size;

		private static int slot(int key, int mask) {
			int h = key * 0x9E3779B9;
			return (h ^ h >>> 16) & mask;
		}

		@SuppressWarnings("unchecked")
		V get(int key) {
			Object[] v = vals;
			int mask = v.length - 1;
			for (int i = slot(key, mask); v[i] != null; i = i + 1 & mask) {
				if (keys[i] == key) {
					return (V)v[i];
				}
			}
			return null;
		}

		void put(int key, V value) {
			int mask = vals.length - 1, i = slot(key, mask);
			for (; vals[i] != null; i = i + 1 & mask) {
				if (keys[i] == key) {
					vals[i] = value;
					return;
				}
			}
			keys[i] = key;
			vals[i] = value;
			if (++size * 2 > vals.length) {
				int[] k = keys;
				Object[] v = vals;
				keys = new int[k.length * 2];
				vals = new Object[v.length * 2];
				mask = vals.length - 1;
				for (int j = 0; j < v.length; j++) {
					if (v[j] != null) {
						for (i = slot(k[j], mask); vals[i] != null; i = i + 1 & mask) {
						}
						keys[i] = k[j];
						vals[i] = v[j];
					}
				}
			}
		}

		@SuppressWarnings("unchecked")
		V remove(int key) {
			int mask = vals.length - 1, i = slot(key, mask);
			for (; vals[i] != null && keys[i] != key; i = i + 1 & mask) {
			}
			Object old = vals[i];
			if (old == null) {
				return null;
			}
			size--;
			for (int j = i + 1 & mask; vals[j] != null; j = j + 1 & mask) { // close the gap: no tombstones
				if ((j - slot(keys[j], mask) & mask) >= (j - i & mask)) {
					keys[i] = keys[j];
					vals[i] = vals[j];
					i = j;
				}
			}
			vals[i] = null;
			return (V)old;
		}
	}

	// ---------------------------------------------------------------- display lists

	private interface Op {
		void run();
	}

	private static final class DList {
		final ArrayList<Op> ops = new ArrayList<Op>();
		ByteBuffer data;
		long buf;
	}

	private static final IntMap<DList> lists = new IntMap<DList>();
	private static int nextList = 1;
	private static DList rec;
	private static ByteBuffer recData;
	private static int recId;

	/** Adds to the list being compiled. Callers test rec first: the Op (a garbage object per GL call) is only made while compiling. */
	private static boolean record(Op op) {
		rec.ops.add(op);
		return true;
	}

	// ---------------------------------------------------------------- textures

	private static final class Tex {
		long mtl;
		int w, h, levels, format = BGRA8;
		int minF = 0x2702, magF = 0x2601, wrapS = 0x2901, wrapT = 0x2901, maxLevel = 1000, compareMode, compareFunc = 0x203, aniso = 1;
		long sampler, compareSampler;
		int readPass; // lunar-park: the last pass that sampled it
	}

	/** GL internal format -> Metal pixel format (colors round up to 4 channels where Metal has no 3-channel format). */
	private static int pixelFormat(int internal) {
		switch (internal) {
			case 0x1902: case 0x81A5: case 0x81A6: case 0x81A7: case 0x8CAC: case 0x88F0: return DEPTH32F; // depth formats
			case 0x805B: case 0x8054: return 110; // RGBA16, RGB16 -> RGBA16Unorm
			case 0x881A: case 0x881B: return 115; // RGBA16F, RGB16F
			case 0x8814: case 0x8815: return 125; // RGBA32F, RGB32F
			case 0x8229: case 0x1903: return 10; // R8 -> R8Unorm
			case 0x822A: return 20; // R16
			case 0x822D: return 25; // R16F
			case 0x822E: return 55; // R32F
			case 0x822B: return 30; // RG8
			case 0x822C: return 60; // RG16
			case 0x822F: return 65; // RG16F
			case 0x8230: return 105; // RG32F
			case 0x8059: return 90; // RGB10_A2
			case 0x8C3A: return 92; // R11F_G11F_B10F
			default: return BGRA8; // RGBA, RGBA8, RGB, RGB8, ...
		}
	}

	private static final IntMap<Tex> textures = new IntMap<Tex>();
	private static final IntMap<Long> samplers = new IntMap<Long>();
	private static int nextTex = 1, proxyW, proxyH;

	private static Tex tex(int id) {
		Tex t = textures.get(id);
		if (t == null && id != 0) {
			textures.put(id, t = new Tex());
			dirty |= D_TEX;
		}
		return t;
	}

	private static long sampler(Tex t) {
		return t.sampler != 0L ? t.sampler : (t.sampler = sampler(t, false));
	}

	/** Sampler for a sampler2DShadow (compare function from GL_TEXTURE_COMPARE_FUNC, LEQUAL by default). */
	private static long compareSampler(Tex t) {
		return t.compareSampler != 0L ? t.compareSampler : (t.compareSampler = sampler(t, true));
	}

	private static long sampler(Tex t, boolean compare) {
		int key = (t.minF >> 8 & 1) << 2 | t.minF & 3 | (t.magF & 1) << 4 | (int)wrapCode(t.wrapS) << 8 | (int)wrapCode(t.wrapT) << 12
			| (compare ? 1 << 16 | (t.compareFunc & 7) << 17 : 0) | (31 - Integer.numberOfLeadingZeros(t.aniso)) << 20;
		Long s = samplers.get(key);
		if (s == null) {
			long d = send(send(cls("MTLSamplerDescriptor"), "alloc"), "init");
			boolean minLinear = t.minF == 0x2601 || t.minF == 0x2701 || t.minF == 0x2703;
			long mip = t.minF == 0x2700 || t.minF == 0x2701 ? 1L : t.minF == 0x2702 || t.minF == 0x2703 ? 2L : 0L;
			send(d, "setMinFilter:", minLinear ? 1L : 0L);
			send(d, "setMagFilter:", t.magF == 0x2601 ? 1L : 0L);
			send(d, "setMipFilter:", mip);
			send(d, "setSAddressMode:", wrapCode(t.wrapS));
			send(d, "setTAddressMode:", wrapCode(t.wrapT));
			if (t.aniso > 1) {
				send(d, "setMaxAnisotropy:", (long)t.aniso);
			}
			if (compare) {
				send(d, "setCompareFunction:", t.compareFunc & 7);
			}
			samplers.put(key, s = send(device, "newSamplerStateWithDescriptor:", d));
			send(d, "release");
		}
		return s;
	}

	private static long wrapCode(int glWrap) {
		return glWrap == 0x2901 ? 2L : 0L; // repeat, else clamp to edge
	}

	private static int mipCount(int w, int h) {
		return 32 - Integer.numberOfLeadingZeros(Math.max(w, h));
	}

	/** Uploads BGRA (or RGBA when swizzle) pixels at a native address through transient memory and a blit. */
	private static void upload(long mtl, int level, int x, int y, int w, int h, long src, boolean swizzle) {
		long len = (long)w * h * 4;
		copyIn(src, len);
		if (swizzle) {
			for (long i = rOff; i < rOff + len; i += 4) {
				byte r = rView.get((int)i);
				rView.put((int)i, rView.get((int)i + 2));
				rView.put((int)i + 2, r);
			}
		}
		Objc.bufToTex(blit(), rBuf, rOff, w * 4L, len, w, h, mtl, level, x, y);
	}

	static long address(Buffer b) {
		if (b == null) {
			return 0L;
		}
		int elem = b instanceof ByteBuffer ? 1 : b instanceof ShortBuffer ? 2 : b instanceof DoubleBuffer || b instanceof LongBuffer ? 8 : 4;
		return Objc.address(b) + (long)b.position() * elem;
	}

	private static void texImage(int target, int level, int internal, int w, int h, int format, int type, Buffer pixels) {
		flushBatch();
		if (target == 0x8064) { // GL_PROXY_TEXTURE_2D: Minecraft probes the max texture size
			proxyW = w <= 16384 ? w : 0;
			proxyH = h <= 16384 ? h : 0;
			return;
		}
		Tex t = tex(bound[unit]);
		if (t == null || w <= 0 || h <= 0) {
			return;
		}
		if (level == 0) {
			int levels = t.maxLevel < 1000 ? Math.min(t.maxLevel + 1, mipCount(w, h)) : 1, pf = pixelFormat(internal);
			if (t.mtl == 0L || t.w != w || t.h != h || t.levels != levels || t.format != pf) {
				if (t.mtl != 0L) {
					flushClears();
					unlend(t); // lunar-lend
					send(t.mtl, "release");
				}
				t.format = pf;
				t.mtl = newTexture(w, h, levels, pf);
				dirty |= D_TEX;
				t.w = w;
				t.h = h;
				t.levels = levels;
			}
		}
		if (pixels != null) {
			texSubImage(level, 0, 0, w, h, format, type, pixels);
		}
	}

	private static void texSubImage(int level, int x, int y, int w, int h, int format, int type, Buffer pixels) {
		flushBatch();
		Tex t = tex(bound[unit]);
		if (t == null || t.mtl == 0L || level >= t.levels || pixels == null || w <= 0 || h <= 0) {
			return;
		}
		own(t, false); // lunar-lend
		ftUploads++; // lunar-perf: counters for the frame-time recorder
		ftUploadPx += (long)w * h; // lunar-perf
		if (format == 0x1903 && type == 0x1401 && (t.format == 10 || t.format == BGRA8)) { // lunar-compat: GL_RED bytes
			uploadRed(t, level, x, y, w, h, address(pixels));
			return;
		}
		if (t.format != BGRA8 || type != 0x8367 && type != 0x1401 || format != 0x80E1 && format != 0x1908 && format != 0x1907) {
			warnOnce("texture upload format 0x" + Integer.toHexString(format) + "/0x" + Integer.toHexString(type) + " into " + t.format);
			return;
		}
		long src = address(pixels);
		// lunar-compat: GL_UNPACK_ROW_LENGTH / SKIP_PIXELS / SKIP_ROWS (a dirty rectangle out of a larger bitmap). With the
		// row length 0 or w and no skips, rows are taken as tightly packed exactly as before (stride w * bpp, src as given).
		int bpp = format == 0x1907 ? 3 : 4;
		long stride = (long)w * bpp;
		if (unpackRowLength > 0 && unpackRowLength != w || unpackSkipPixels != 0 || unpackSkipRows != 0) {
			if (x < 0 || y < 0 || x + w > Math.max(1, t.w >> level) || y + h > Math.max(1, t.h >> level)) {
				warnOnce("texture upload outside the texture");
				return;
			}
			stride = ((long)(unpackRowLength > 0 ? unpackRowLength : w) * bpp + unpackAlignment - 1) / unpackAlignment * unpackAlignment;
			src += unpackSkipRows * stride + (long)unpackSkipPixels * bpp;
		}
		if (format == 0x1907) { // RGB bytes (pack noise textures): expand to RGBA
			ByteBuffer rgba = ByteBuffer.allocateDirect(w * h * 4);
			ByteBuffer rgb = Objc.wrap(src, stride * (h - 1) + (long)w * 3); // lunar-compat: up to the last pixel of the last row
			for (int row = 0, i = 0; row < h; row++) {
				for (int col = 0, s = (int)(row * stride); col < w; col++, i += 4, s += 3) {
					rgba.put(i, rgb.get(s)).put(i + 1, rgb.get(s + 1)).put(i + 2, rgb.get(s + 2)).put(i + 3, (byte)-1);
				}
			}
			upload(t.mtl, level, x, y, w, h, Objc.address(rgba), true);
			return;
		}
		if (stride != w * 4L) { // lunar-compat: source rows wider than the rectangle
			uploadRows(t.mtl, level, x, y, w, h, src, stride, format == 0x1908);
			return;
		}
		upload(t.mtl, level, x, y, w, h, src, format == 0x1908);
	}

	/**
	 * lunar-compat: upload() for 4-byte pixels whose source rows are stride bytes apart (GL_UNPACK_ROW_LENGTH): each row's
	 * w pixels are packed tight into transient memory, so nothing past the last pixel of the caller's last row is read.
	 */
	private static void uploadRows(long mtl, int level, int x, int y, int w, int h, long src, long stride, boolean swizzle) {
		long len = (long)w * h * 4;
		alloc(len);
		for (int row = 0; row < h; row++) {
			Objc.memcpy(rAddr + rOff + (long)row * w * 4, src + row * stride, w * 4L);
		}
		if (swizzle) {
			for (long i = rOff; i < rOff + len; i += 4) {
				byte r = rView.get((int)i);
				rView.put((int)i, rView.get((int)i + 2));
				rView.put((int)i + 2, r);
			}
		}
		Objc.bufToTex(blit(), rBuf, rOff, w * 4L, len, w, h, mtl, level, x, y);
	}

	// lunar-compat: glPixelStorei state (GL defaults; glPixelStorei keeps only valid values). Unpack: read by uploadRed
	// always, and by the BGRA/RGBA/RGB paths of texSubImage when a row length or skip is set. Pack alignment: read by the
	// ByteBuffer glReadPixels. All five are returned by glGetInteger.
	private static int unpackAlignment = 4, unpackRowLength, unpackSkipPixels, unpackSkipRows, packAlignment = 4;

	/**
	 * lunar-compat: format GL_RED, type GL_UNSIGNED_BYTE (one byte per pixel; single-channel glyph atlases). Into a GL_RED /
	 * GL_R8 texture (Metal R8Unorm) the bytes go in as they are, and Metal samples a one-channel texture as (r, 0, 0, 1),
	 * which is what OpenGL returns for GL_RED. Into an RGBA (BGRA8) texture they are expanded to (r, 0, 0, 1). Source rows
	 * follow GL_UNPACK_ALIGNMENT / ROW_LENGTH / SKIP_PIXELS / SKIP_ROWS.
	 */
	private static void uploadRed(Tex t, int level, int x, int y, int w, int h, long src) {
		if (x < 0 || y < 0 || x + w > Math.max(1, t.w >> level) || y + h > Math.max(1, t.h >> level)) {
			warnOnce("GL_RED texture upload outside the texture");
			return;
		}
		long stride = ((unpackRowLength > 0 ? unpackRowLength : w) + unpackAlignment - 1L) / unpackAlignment * unpackAlignment;
		src += unpackSkipRows * stride + unpackSkipPixels;
		if (t.format == 10) {
			long len = (long)w * h;
			if (stride == w) {
				copyIn(src, len);
			} else { // padded rows: packed tight, never reading past the last pixel of the caller's last row
				alloc(len);
				for (int row = 0; row < h; row++) {
					Objc.memcpy(rAddr + rOff + (long)row * w, src + row * stride, w);
				}
			}
			Objc.bufToTex(blit(), rBuf, rOff, w, len, w, h, t.mtl, level, x, y);
			return;
		}
		ByteBuffer red = Objc.wrap(src, stride * (h - 1) + w);
		ByteBuffer bgra = ByteBuffer.allocateDirect(w * h * 4);
		for (int row = 0, i = 0; row < h; row++) {
			for (int col = 0; col < w; col++, i += 4) {
				bgra.put(i, (byte)0).put(i + 1, (byte)0).put(i + 2, red.get((int)(row * stride) + col)).put(i + 3, (byte)-1);
			}
		}
		upload(t.mtl, level, x, y, w, h, Objc.address(bgra), false);
	}

	/** Blocking read of a texture region (GL row order) into dst. */
	private static void readback(long mtl, int level, int x, int y, int w, int h, long dst, boolean swizzle) {
		flushBatch();
		if (mtl == 0L || w <= 0 || h <= 0) {
			return;
		}
		long len = (long)w * h * 4;
		long buf = objc_msgSend(device, sel("newBufferWithLength:options:"), len, 0L);
		Objc.texToBuf(blit(), mtl, level, x, y, w, h, buf, 0, w * 4L, len);
		boolean swapped = swizzle && swapOnGpu(buf, w, h);
		finish();
		Objc.memcpy(dst, send(buf, "contents"), len);
		send(buf, "release");
		if (swizzle && !swapped) {
			swapOnCpu(Objc.view(dst, len).asIntBuffer(), new int[4096]);
		}
	}

	private static void swapOnCpu(IntBuffer px, int[] part) {
		for (int at = 0, n = px.capacity(); at < n; at += part.length) {
			int c = Math.min(part.length, n - at);
			px.position(at);
			px.get(part, 0, c);
			swap(part, c);
			px.position(at);
			px.put(part, 0, c);
		}
	}

	private static void swap(int[] a, int n) {
		for (int i = 0; i < n; i++) {
			int p = a[i];
			a[i] = p & 0xFF00FF00 | p >>> 16 & 0xFF | (p & 0xFF) << 16;
		}
	}

	// lunar-readback: BGRA <-> RGBA of a read-back buffer on the GPU. Read-backs are rare (a screenshot, a replay mod's
	// thumbnail), so the Java loop over the bytes ran uncompiled: about 27 ms of a 50 ms freeze at 3600x2200.
	private static final String SWAP_SRC = "#include <metal_stdlib>\nusing namespace metal;\n"
		+ "kernel void gswap(device uchar4* p [[buffer(0)]], uint i [[thread_position_in_grid]]) { p[i] = p[i].zyxw; }\n";
	private static final int SWAP_MIN = 64 * 64; // pixels; below it the loop is quicker than another encoder
	private static volatile long swapPipe; // 0 = not built (yet): swap on the CPU
	private static ByteBuffer swapSizes;

	/** Builds the swap in the background, because the compile takes about 60 ms. */
	private static void buildSwap() {
		// two MTLSize arguments: arm64 passes structs over 16 bytes by address, x86-64 does not
		if (!"aarch64".equals(System.getProperty("os.arch"))) {
			return;
		}
		Thread t = new Thread("Graft read-back shader") {
			@Override
			public void run() {
				long pool = Objc.objc_autoreleasePoolPush();
				try {
					ByteBuffer err = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
					long lib = objc_msgSend(device, sel("newLibraryWithSource:options:error:"), nsString(SWAP_SRC), 0L, Objc.address(err));
					long fn = lib == 0L ? 0L : send(lib, "newFunctionWithName:", nsString("gswap"));
					if (fn != 0L) {
						swapPipe = objc_msgSend(device, sel("newComputePipelineStateWithFunction:error:"), fn, Objc.address(err));
						send(fn, "release");
					}
					if (lib != 0L) {
						send(lib, "release");
					}
				} catch (Throwable e) {
					LOG.warn("Graft: read-backs swap their colours on the CPU", e);
				} finally {
					Objc.objc_autoreleasePoolPop(pool);
				}
			}
		};
		t.setDaemon(true);
		t.start();
	}

	/** Encodes the swap behind the copy into buf. False = the caller has to swap. */
	private static boolean swapOnGpu(long buf, int w, int h) {
		long pipe = swapPipe;
		if (pipe == 0L || (long)w * h < SWAP_MIN) {
			return false;
		}
		if (swapSizes == null) {
			swapSizes = ByteBuffer.allocateDirect(48).order(ByteOrder.nativeOrder());
		}
		endEncoders();
		long enc = send(cmd(), "computeCommandEncoder");
		send(enc, "setComputePipelineState:", pipe);
		objc_msgSend(enc, sel("setBuffer:offset:atIndex:"), buf, 0L, 0L);
		swapSizes.putLong(0, (long)w * h).putLong(8, 1L).putLong(16, 1L);
		swapSizes.putLong(24, send(pipe, "threadExecutionWidth")).putLong(32, 1L).putLong(40, 1L);
		long at = Objc.address(swapSizes);
		send(enc, "dispatchThreads:threadsPerThreadgroup:", at, at + 24);
		send(enc, "endEncoding");
		return true;
	}


	// ---------------------------------------------------------------- buffers, framebuffers

	private static final class Vbo {
		long buf, cpu;
		// lunar-compat: byte length of buf, and the byte range [drawnLo, drawnHi) that draws encoded from buf since it was
		// created read (drawn = there is one). buf is a shared-storage MTLBuffer, so cpu (its contents) is the CPU-side
		// copy that glBufferSubData edits; see bufferSubData.
		long size, drawnLo, drawnHi;
		boolean drawn;
	}

	private static final class Fbo {
		final int[] color = new int[16];
		int depth, depthTex, read;
		int[] draw = {0}; // glDrawBuffers: attachment index per fragment output, -1 = GL_NONE
	}

	private static final IntMap<Vbo> vbos = new IntMap<Vbo>();
	private static final HashMap<Integer, Fbo> fbos = new HashMap<Integer, Fbo>();
	private static final HashMap<Integer, Long> renderbuffers = new HashMap<Integer, Long>();
	private static int nextBuffer = 1, nextFbo = 1, nextRb = 1, arrayBuffer, drawFb, readFb, boundRb;

	/** The read attachment (glReadBuffer) of a framebuffer. */
	private static long fbColor(int fb) {
		if (fb == 0) {
			syncDefault();
			flushWindow();
			if (heldWindow != 0) {
				applyClear(0);
			}
			return defColor;
		}
		Fbo f = fbos.get(fb);
		Tex t = f == null ? null : textures.get(f.color[f.read]);
		return t == null ? 0L : t.mtl;
	}

	private static long fbDepth(int fb) {
		if (fb == 0) {
			syncDefault();
			flushWindow();
			if (heldWindow != 0) {
				applyClear(0);
			}
			return defDepth;
		}
		Fbo f = fbos.get(fb);
		if (f == null) {
			return 0L;
		}
		if (f.depthTex != 0) {
			Tex t = textures.get(f.depthTex);
			return t == null ? 0L : t.mtl;
		}
		Long d = renderbuffers.get(f.depth);
		return d == null ? 0L : d;
	}

	private static final long[] passColor = new long[8];
	private static final int[] encFormats = new int[8];
	private static int encColors;

	/** Starts a render pass on the draw framebuffer, clearing what is asked. Returns false if it has no color. */
	private static boolean beginPass(boolean clearC, boolean clearD) {
		if (winTex != 0L) { // lunar-window
			flushWindow();
			if (drawFb == 0 && !clearC && !clearD) {
				return true; // the pass it began goes on
			}
		}
		double cr = clearR, cg = clearG, cb = clearB, ca0 = clearA, cd = clearDepth;
		int held = drawFb == 0 ? heldWindow : drawFb == heldFb ? heldMask : 0;
		if (held != 0) { // lunar-gpu: the pass starts with the clear glClear held back (see holdClear)
			double[] h = drawFb == 0 ? heldWindowColor : heldColor;
			if ((held & 0x4000) != 0 && !clearC) {
				clearC = true;
				cr = h[0];
				cg = h[1];
				cb = h[2];
				ca0 = h[3];
			}
			if ((held & 0x100) != 0 && !clearD) {
				clearD = true;
				cd = drawFb == 0 ? heldWindowDepth : heldDepth;
			}
			if (drawFb == 0) {
				heldWindow = 0;
			} else {
				heldFb = heldMask = 0;
			}
		}
		ownTargets(clearC);
		if (parkEnc != 0L && drawFb == parkFb && !clearC && !clearD) {
			resume();
			return true;
		}
		if (canPark(drawFb)) { // lunar-park
			if (parkEnc == 0L && renc != 0L) {
				park();
			} else {
				endPass();
			}
		} else {
			endEncoders();
		}
		boolean solo = cmd == 0L;
		if (drawFb == 0) {
			syncDefault(); // may recreate the default targets (window resized): before reading them
		}
		long depth = fbDepth(drawFb), size = 0L;
		encColors = 0;
		if (drawFb == 0) {
			passColor[0] = defColor;
			encFormats[0] = BGRA8;
			encColors = 1;
		} else {
			Fbo f = fbos.get(drawFb);
			if (f != null) {
				for (int k = 0; k < f.draw.length && k < 8; k++) {
					Tex t = f.draw[k] >= 0 ? textures.get(f.color[f.draw[k]]) : null;
					passColor[k] = t != null ? t.mtl : 0L;
					encFormats[k] = t != null && t.mtl != 0L ? t.format : 0;
					encColors = k + 1;
				}
			}
		}
		for (int k = 0; k < encColors && size == 0L; k++) {
			size = passColor[k];
		}
		if (size == 0L) {
			size = depth;
		}
		if (size == 0L) {
			return false;
		}
		long rpd = send(cls("MTLRenderPassDescriptor"), "renderPassDescriptor");
		long cas = send(rpd, "colorAttachments");
		for (int k = 0; k < encColors; k++) {
			if (passColor[k] == 0L) {
				continue;
			}
			long ca = send(cas, "objectAtIndexedSubscript:", k);
			send(ca, "setTexture:", passColor[k]);
			send(ca, "setLoadAction:", clearC ? 2L : 1L);
			send(ca, "setStoreAction:", 1L);
			if (clearC) {
				float[] c = clearColors != null && k < clearColors.length ? clearColors[k] : null;
				if (c != null) {
					Objc.clearColor(ca, c[0], c[1], c[2], c[3]);
				} else {
					Objc.clearColor(ca, cr, cg, cb, ca0);
				}
			}
		}
		if (depth != 0L) {
			long da = send(rpd, "depthAttachment");
			send(da, "setTexture:", depth);
			send(da, "setLoadAction:", clearD ? 2L : 1L);
			send(da, "setStoreAction:", 1L);
			if (clearD) {
				objc_msgSend(da, sel("setClearDepth:"), cd);
			}
		}
		if (heldOld) {
			passOver(passColor[0], depth, clearC && clearD);
		}
		passCmd();
		if (encColors == 1 && !cmdOther && cmdColor == 0L) {
			cmdColor = passColor[0];
			cmdDepth = depth;
		} else if (encColors != 1 || cmdColor != passColor[0] || cmdDepth != depth) {
			cmdOther = true;
		}
		renc = send(cmd, "renderCommandEncoderWithDescriptor:", rpd);
		passId = ++passes;
		if (solo) {
			soloPass = passId;
		}
		encFb = drawFb;
		lastPassFb = drawFb;
		encW = (int)send(size, "width");
		encH = (int)send(size, "height");
		encDepth = depth != 0L;
		send(renc, "setFrontFacingWinding:", 0L); // GL's CCW front faces are clockwise after the y flip
		freshEncoder();
		return true;
	}

	/** Every state is sent again. */
	private static void freshEncoder() {
		encGen++;
		curPipe = curDepthState = 0L;
		java.util.Arrays.fill(curTex, -1L);
		java.util.Arrays.fill(curSamp, -1L);
		java.util.Arrays.fill(curBuf, -1L);
		java.util.Arrays.fill(curProgTex, -1L); // a new encoder starts with nothing bound
		java.util.Arrays.fill(curProgSamp, -1L);
		curCull = -1;
		curVx = curVy = curVw = curVh = -1;
		curSx = curSy = curSw = curSh = -1;
		curBiasU = curBiasF = Float.NaN;
		resync();
	}

	// ---------------------------------------------------------------- clears without a pass of their own (lunar-gpu)

	// Every glClear used to end the render pass and start another, and each pass loads and stores the whole color and depth
	// target. 1.8.9 with Lunar clears depth five times between the world and the end of the frame and clears both the window
	// and the HUD framebuffer before switching away and back: 13 passes a frame. Now a depth-only clear of the framebuffer
	// being drawn is a depth-only triangle in the open pass, and any other clear is held back and becomes the load action of
	// the next pass on that framebuffer. A held clear is applied before anything can see or replace the target: endEncoders
	// (every pass on another framebuffer, blit, read-back, present) for framebuffer objects, fbColor/fbDepth/present for the
	// window (GL cannot sample it, so passes on other framebuffers may come first), and flushClears before attachments change.
	private static final boolean MERGE_CLEARS = !"false".equals(System.getProperty("graft.mergeClears"));
	private static int heldFb, heldMask, heldWindow; // glClear mask bits; heldFb 0 = none
	private static final double[] heldColor = new double[4], heldWindowColor = new double[4];
	private static double heldDepth, heldWindowDepth;
	private static final HashMap<String, Long> clearPipes = new HashMap<String, Long>();
	private static final ByteBuffer clearB4 = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder());
	private static final long clearAddr = Objc.address(clearB4);

	private static void holdClear(boolean c, boolean d) {
		if (drawFb != 0) {
			flushWindow(); // lunar-window: before the texture it shows may be cleared
			ownTargets(c); // lunar-lend: now, not when the clear runs: a copy or read-back may have looked the texture up by then
		}
		if (heldFb == 0 && parkEnc == 0L && renc != 0L && canPark(drawFb)) {
			park(); // lunar-park: the clear is the start of a pass that may run first
		} else if (heldFb != drawFb || drawFb == 0) { // the same framebuffer again: the later clear adds to (or replaces) the held one
			endEncoders();
		}
		double[] color = drawFb == 0 ? heldWindowColor : heldColor;
		if (c) {
			color[0] = clearR;
			color[1] = clearG;
			color[2] = clearB;
			color[3] = clearA;
		}
		int mask = (c ? 0x4000 : 0) | (d ? 0x100 : 0);
		if (drawFb == 0) {
			syncDefault(); // the window's size is read (render scale) before the held clear runs
			if (c) {
				dropWindow(); // lunar-window: covered
			}
			heldWindow |= mask;
			heldWindowDepth = d ? clearDepth : heldWindowDepth;
		} else {
			heldFb = drawFb;
			heldMask |= mask;
			heldDepth = d ? clearDepth : heldDepth;
		}
	}

	/** Runs the clear held for a framebuffer now, as a pass of its own. */
	private static void applyClear(int fb) {
		int draw = drawFb;
		drawFb = fb;
		if (!beginPass(false, false)) {
			heldFb = heldMask = 0; // no attachments: nothing to clear
		}
		drawFb = draw;
	}

	/** Before attachments are replaced or deleted. */
	private static void flushClears() {
		if (heldFb != 0) {
			endEncoders();
		}
		unpark();
	}

	/** Clears the depth buffer of the open pass. Like the load action it ignores the scissor, the viewport and the depth mask. */
	private static boolean clearDepthInPass() {
		String k = java.util.Arrays.toString(encFormats) + encColors;
		Long p = clearPipes.get(k);
		if (p == null) {
			long pd = send(send(cls("MTLRenderPipelineDescriptor"), "alloc"), "init");
			send(pd, "setVertexFunction:", clearVfn);
			for (int i = 0; i < encColors; i++) {
				if (encFormats[i] != 0) {
					long ca = send(send(pd, "colorAttachments"), "objectAtIndexedSubscript:", i);
					send(ca, "setPixelFormat:", encFormats[i]);
					send(ca, "setWriteMask:", 0L);
				}
			}
			send(pd, "setDepthAttachmentPixelFormat:", DEPTH32F);
			clearPipes.put(k, p = newPipeline(pd));
		}
		if (p == 0L) {
			return false;
		}
		long e = renc;
		objc_msgSend(e, S_RENDER_PIPELINE, p);
		objc_msgSend(e, S_DEPTH_STATE, depthState(1 | 7 << 1 | 16)); // always passes, writes
		objc_msgSend(e, S_CULL, 0L);
		Objc.viewport(e, 0, 0, encW, encH);
		Objc.scissor(e, 0, 0, encW, encH);
		objc_msgSend(e, S_BIAS, 0f, 0f, 0f);
		clearB4.putFloat(0, (float)clearDepth);
		objc_msgSend(e, S_VBYTES, clearAddr, 4L, 30L);
		objc_msgSend(e, S_DRAW, 3L, 0L, 3L);
		curPipe = curDepthState = 0L; // the next draw sets its own state again
		curCull = -1;
		curVx = curVy = curVw = curVh = -1;
		curSx = curSy = curSw = curSh = -1;
		curBiasU = curBiasF = Float.NaN;
		dirty |= D_DYN; // prepare() looks at those only when this is set
		return true;
	}

	// ---------------------------------------------------------------- the window's picture (lunar-window)

	// At the end of a frame the game draws its framebuffer over the whole window, one texel to one pixel, and does nothing
	// more with either before it swaps. That was a full-screen pass with a depth buffer, only for the next pass (blend or
	// present) to read the copy. windowCopy recognises the draw and keeps the texture as the window's picture (winTex, which
	// blend and present then read); anything else that touches the window, or could change the texture, draws the copy first
	// (flushWindow). After the swap the window's content is undefined in GL: here it is the clear held for it.
	private static final boolean WINDOW_DIRECT = !"false".equals(System.getProperty("graft.windowDirect"));
	private static long winTex, winPipe; // winTex is retained

	/** True if these four vertices only copy a texture of the window's size over the window (alpha masked, as the game does it): kept, nothing is drawn. */
	private static boolean windowCopy(int stride, int[] fmt, int[] off, long addr) {
		Tex t = texOn(0);
		if (t == null || t.w != defW || t.h != defH || t.format != BGRA8 || encFb == 0 && renc != 0L || Programs.current != null || layer == 0L
			|| st.blend || st.alphaTest || st.depthTest || st.scissorTest || st.fog || st.lighting || st.colorMask != 7
			|| texOn(1) != null || texOn(2) != null || envCode(0) != 3 || st.env[0] == 0x0104 || t.minF != 0x2600 && t.minF != 0x2601
			|| vx != 0 || vy != 0 || vw != defW || vh != defH || fmt[POS] != 30 || fmt[TEX0] != 29) {
			return false;
		}
		syncDefault();
		if (t.w != defW || t.h != defH) {
			return false;
		}
		ByteBuffer v = Objc.view(addr, 4L * stride);
		mul(tmp2, prStack[prTop], mvStack[mvTop]);
		float[] m = tmp2, x = texStack[0][texTop[0]];
		int corners = 0;
		for (int i = 0; i < 4; i++) {
			int o = i * stride, p = o + off[POS], q = o + off[TEX0];
			float px = v.getFloat(p), py = v.getFloat(p + 4), pz = v.getFloat(p + 8), tx = v.getFloat(q), ty = v.getFloat(q + 4);
			float cx = m[0] * px + m[4] * py + m[8] * pz + m[12], cy = m[1] * px + m[5] * py + m[9] * pz + m[13];
			float cz = m[2] * px + m[6] * py + m[10] * pz + m[14], cw = m[3] * px + m[7] * py + m[11] * pz + m[15];
			float u = x[0] * tx + x[4] * ty + x[12], w = x[1] * tx + x[5] * ty + x[13];
			int cu = Math.round(u), cv = Math.round(w);
			// Within a hundredth of a pixel of the window's corner that belongs to this corner of the texture.
			if (cu < 0 || cu > 1 || cv < 0 || cv > 1 || Math.abs(cw - 1F) > 1e-6F || Math.abs(cz) > 1F || Math.abs(cx - (2 * cu - 1)) * defW > 0.02F
				|| Math.abs(cy - (2 * cv - 1)) * defH > 0.02F || Math.abs(u - cu) * defW > 0.01F || Math.abs(w - cv) * defH > 0.01F
				|| !(fmt[COL] == 9 ? v.getInt(o + off[COL]) == -1 : fmt[COL] == 0 && color[0] == 1F && color[1] == 1F && color[2] == 1F)) {
				return false;
			}
			corners |= cu + 2 * cv + 1 << 4 * i;
		}
		// Each corner once, in order around the window: counterclockwise (GL's front) or the other way.
		boolean front = corners == 0x3421 || corners == 0x1342 || corners == 0x2134 || corners == 0x4213;
		if (!front && (corners != 0x2431 && corners != 0x1243 && corners != 0x3124 && corners != 0x4312 || st.cull) || st.cull && st.cullFace != 0x405) {
			return false;
		}
		endEncoders(); // the texture is finished: drawing into it again begins a pass, which flushes
		dropWindow();
		winTex = send(t.mtl, "retain");
		winOwner = t;
		if (TR != null) TR.println("    DRAW kept as the window's picture"); // lunar-trace
		return true;
	}

	private static void dropWindow() {
		if (winTex != 0L) {
			send(winTex, "release");
			winTex = 0L;
		}
	}

	/** Draws the copy windowCopy left out; leaves the window's pass open. */
	private static void flushWindow() {
		if (winTex == 0L) {
			return;
		}
		long t = winTex;
		int draw = drawFb;
		winTex = 0L;
		drawFb = 0;
		if (beginPass(false, false)) {
			if (winPipe == 0L) {
				winPipe = copyPipeline(14L, DEPTH32F, false); // the game leaves the window's alpha alone
			}
			long e = renc;
			objc_msgSend(e, S_RENDER_PIPELINE, winPipe);
			objc_msgSend(e, S_FTEX, t, 0L);
			objc_msgSend(e, S_DRAW, 3L, 0L, 3L);
			curTex[0] = -1L;
		}
		drawFb = draw;
		send(t, "release");
	}

	/** What the window shows: the texture to blend or present. */
	private static long picture() {
		return winTex != 0L ? winTex : defColor;
	}

	// ---------------------------------------------------------------- vertex arrays and draws

	// Vertex attribute slots: 0-4 are GL's fixed arrays (and gl_Vertex/gl_Color/... locations), 5-15 generic attributes
	// (glVertexAttribPointer; OptiFine binds mc_Entity 10, mc_midTexCoord 11, at_tangent 12).
	static final int POS = 0, COL = 1, TEX0 = 2, TEX1 = 3, NRM = 4, SLOTS = 16;
	private static final boolean[] arrOn = new boolean[SLOTS], arrNorm = new boolean[SLOTS];
	private static final int[] arrSize = new int[SLOTS], arrType = new int[SLOTS], arrStride = new int[SLOTS], arrVbo = new int[SLOTS];
	private static final long[] arrAddr = new long[SLOTS];

	static {
		java.util.Arrays.fill(arrSize, 4);
		java.util.Arrays.fill(arrType, 0x1406);
	}


	// The draw being issued.
	private static final long[] dBuf = new long[SLOTS], dOff = new long[SLOTS];
	private static final int[] dFmt = new int[SLOTS], dStride = new int[SLOTS];

	private static int typeBytes(int type) {
		switch (type) {
			case 0x1400: case 0x1401: return 1;
			case 0x1402: case 0x1403: return 2;
			case 0x140A: return 8;
			default: return 4;
		}
	}

	static int metalFormat(int attr, int size, int type) {
		if (attr >= 5 && !arrNorm[attr]) { // generic, not normalized: integers converted to float
			switch (type) {
				case 0x1401: return size == 4 ? 3 : size == 3 ? 2 : size == 2 ? 1 : 45;
				case 0x1400: return size == 4 ? 6 : size == 3 ? 5 : size == 2 ? 4 : 46;
				case 0x1402: return size == 4 ? 18 : size == 3 ? 17 : size == 2 ? 16 : 50;
				case 0x1403: return size == 4 ? 15 : size == 3 ? 14 : size == 2 ? 13 : 49;
				default:
			}
		} else if (attr >= 5 && type == 0x1402) {
			return size == 4 ? 24 : size == 3 ? 23 : size == 2 ? 22 : 52;
		}
		switch (type) {
			case 0x1406: return 28 + size - 1; // float..float4
			case 0x1401: return size == 4 ? 9 : size == 3 ? 8 : size == 2 ? 7 : 47; // unsigned byte, normalized
			case 0x1400: return size == 4 ? 12 : size == 3 ? 11 : size == 2 ? 10 : 48; // byte, normalized
			case 0x1402:
				if (attr == NRM) {
					return size == 4 ? 24 : 23;
				}
				return size == 4 ? 18 : size == 3 ? 17 : size == 2 ? 16 : 50; // short, integer values as float
			case 0x1403: return size == 4 ? 15 : size == 3 ? 14 : size == 2 ? 13 : 49;
			default: return 0;
		}
	}

	private static void setPointer(int attr, int size, int type, int stride, long addr, int vbo) {
		arrSize[attr] = size;
		arrType[attr] = type;
		arrStride[attr] = stride != 0 ? stride : size * typeBytes(type);
		arrAddr[attr] = addr;
		arrVbo[attr] = vbo;
		if (attr < 5) {
			arrFmt[attr] = metalFormat(attr, size, type);
			arrBytes[attr] = size * typeBytes(type);
		}
	}

	private static final int[] arrFmt = new int[5], arrBytes = new int[5];

	/** Fixed function draws with at most this many vertex bytes are copied into the frame's memory (see drawArraysImpl). */
	static int copyMax = Integer.getInteger("graft.copyMax", 4096);

	/**
	 * lunar-cpu: a small draw from one interleaved vertex buffer (a model part, a cached line of text) as if it came from
	 * the Tessellator: copying a few hundred bytes costs less than binding the buffer once per attribute, needs no new
	 * binding when the draw before had the same layout, and lets draws with the same state become one. The vertices are read
	 * now, which is when GL reads them. False = not that kind of draw.
	 */
	private static boolean streamArrays(int mode, int first, int count) {
		int stride = arrStride[POS], vbo = arrVbo[POS];
		long len = (long)count * stride, lo = Long.MAX_VALUE, hi = Long.MIN_VALUE;
		if (!arrOn[POS] || len > copyMax || stride <= 0) {
			return false;
		}
		for (int i = 5; i < SLOTS; i++) {
			if (arrOn[i]) {
				return false;
			}
		}
		for (int i = 0; i < 5; i++) {
			if (arrOn[i]) {
				if (arrStride[i] != stride || arrVbo[i] != vbo || arrFmt[i] == 0) {
					return false;
				}
				lo = Math.min(lo, arrAddr[i]);
				hi = Math.max(hi, arrAddr[i] + arrBytes[i]);
			}
		}
		if (hi - lo > stride) {
			return false;
		}
		long src = lo + (long)first * stride, bytes = len - stride + (hi - lo);
		if (vbo != 0) {
			Vbo v = vbos.get(vbo);
			if (v == null || v.buf == 0L || src < 0L || src + bytes > v.size) {
				return false;
			}
			src += v.cpu;
		}
		for (int i = 0; i < 5; i++) {
			dFmt[i] = arrOn[i] ? arrFmt[i] : 0;
			dStride[i] = stride;
			dOff[i] = arrAddr[i] - lo;
		}
		clearGeneric();
		stream(mode, count, stride, src, bytes);
		return true;
	}

	/** Resolves enabled arrays for vertices [first, first+count) into dBuf/dOff (client memory copied, VBOs bound). */
	private static boolean gatherArrays(int first, int count, DList into) {
		long min = Long.MAX_VALUE, max = 0;
		for (int i = 0; i < SLOTS; i++) {
			dFmt[i] = 0;
			if (!arrOn[i]) {
				continue;
			}
			int f = metalFormat(i, arrSize[i], arrType[i]);
			if (f == 0) {
				warnOnce("vertex type 0x" + Integer.toHexString(arrType[i]));
				continue;
			}
			dFmt[i] = f;
			dStride[i] = arrStride[i];
			long start = arrAddr[i] + (long)first * arrStride[i], end = start + (long)(count - 1) * arrStride[i] + arrSize[i] * typeBytes(arrType[i]);
			if (arrVbo[i] != 0) {
				Vbo v = vbos.get(arrVbo[i]);
				if (v == null || v.buf == 0L) {
					return false;
				}
				if (into == null) {
					dBuf[i] = v.buf;
					dOff[i] = start;
					if (!v.drawn || start < v.drawnLo) { // lunar-compat: a later glBufferSubData must not change these bytes
						v.drawnLo = start;
					}
					if (!v.drawn || end > v.drawnHi) {
						v.drawnHi = end;
					}
					v.drawn = true;
					continue;
				}
				start += v.cpu;
				end += v.cpu;
			}
			dBuf[i] = 0L;
			dOff[i] = start;
			min = Math.min(min, start);
			max = Math.max(max, end);
		}
		if (dFmt[POS] == 0) {
			return false;
		}
		if (max > min) {
			long len = max - min;
			long base;
			if (into != null) {
				ByteBuffer d = into.data;
				int pos = (d == null ? 0 : d.position() + 3) & ~3;
				long reserve = Math.max(len, (long)count * dStride[POS]);
				if (d == null || d.capacity() < pos + reserve) {
					ByteBuffer n = ByteBuffer.allocateDirect((int)Math.max(pos + reserve, d == null ? 65536 : d.capacity() * 2L)).order(ByteOrder.nativeOrder());
					if (d != null) {
						d.flip();
						n.put(d);
					}
					into.data = d = n;
				}
				d.position(pos);
				d.put(Objc.wrap(min, len));
				d.position((int)(pos + reserve));
				base = pos;
			} else {
				copyIn(min, len);
				base = rOff;
			}
			for (int i = 0; i < SLOTS; i++) {
				if (dFmt[i] != 0 && (dBuf[i] == 0L || into != null)) {
					dBuf[i] = into != null ? -1L : rBuf;
					dOff[i] = base + dOff[i] - min;
				}
			}
		}
		return true;
	}

	/** A draw compiled into a display list; its vertices live in the list's buffer. */
	private static final class ListDraw implements Op {
		final DList list;
		final int mode;
		int count;
		final int[] fmt = new int[SLOTS], stride = new int[SLOTS];
		final long[] off = new long[SLOTS];

		ListDraw(DList list, int mode, int count) {
			this.list = list;
			this.mode = mode;
			this.count = count;
			System.arraycopy(dFmt, 0, fmt, 0, SLOTS);
			System.arraycopy(dStride, 0, stride, 0, SLOTS);
			System.arraycopy(dOff, 0, off, 0, SLOTS);
		}

		/** Merges the next quads into this draw when they share the layout and follow it in the list buffer. */
		boolean append(int mode, int count) {
			if (this.mode != 7 || mode != 7) {
				return false;
			}
			for (int i = 0; i < SLOTS; i++) {
				if (fmt[i] != dFmt[i] || fmt[i] != 0 && (stride[i] != dStride[i] || dOff[i] != off[i] + (long)this.count * stride[i])) {
					return false;
				}
			}
			this.count += count;
			return true;
		}

		@Override
		public void run() {
			if (list.buf == 0L) {
				return;
			}
			for (int i = 0; i < SLOTS; i++) {
				dFmt[i] = fmt[i];
				dStride[i] = stride[i];
				dOff[i] = off[i];
				dBuf[i] = list.buf;
			}
			dGeneric = true;
			draw(mode, count);
		}
	}

	private static void addListDraw(int mode, int count) {
		Op last = rec.ops.isEmpty() ? null : rec.ops.get(rec.ops.size() - 1);
		if (!(last instanceof ListDraw && ((ListDraw)last).append(mode, count))) {
			rec.ops.add(new ListDraw(rec, mode, count));
		}
	}

	// ---------------------------------------------------------------- native submit + batching
	// lunar-cpu: Tessellator draws, immediate-mode quads and small vertex buffer draws are written straight into the frame's
	// memory. The state of a quad draw goes to the encoder at once, only the Metal draw call waits: when the next quads have
	// the same layout and prepare() finds nothing to change on the encoder, they are appended and one call draws both (same
	// state, same order). Whatever changes something on the encoder (chg()) or ends it issues the waiting call first.
	// So it no longer matters what is set and set back in between; before, any GL call ended a batch.

	private static int pendCount;
	private static long pendBase, pendEnd;
	private static Ring pendRing;
	private static final int[] pendFmt = new int[5], pendOff = new int[5];
	private static int pendStride;
	private static float pendHand;
	private static boolean dGeneric = true; // dFmt may name generic attributes

	private static void clearGeneric() {
		if (dGeneric) {
			for (int i = 5; i < SLOTS; i++) {
				dFmt[i] = 0;
			}
			dGeneric = false;
		}
	}

	/** Issues the waiting draw. */
	static void flushBatch() {
		if (pendCount != 0) {
			int n = pendCount;
			pendCount = 0;
			if (partCount != 0) {
				bindParts();
			}
			emit(7, n, pendBase);
		}
	}

	/** Called before anything is changed on the encoder. */
	private static void chg() {
		if (pendCount != 0) {
			flushBatch();
		}
	}

	/** Room for vertices: like alloc, but a whole number of vertices after the buffer bound now, so that no new binding is needed. */
	private static Ring vertexRoom(long len, int stride) {
		ArrayList<Ring> rs = rings[frame];
		if (ringIdx < rs.size()) {
			Ring r = rs.get(ringIdx);
			long o = (r.used + 15) & ~15L;
			if (r.buf == curBuf[1 + POS] && (stride & 3) == 0) {
				long d = (o + dOff[POS] - curOff[1 + POS]) % stride;
				o += d > 0 ? stride - d : 0;
			}
			if (o + len <= r.size) {
				r.used = o + len;
				rBuf = r.buf;
				rOff = o;
				rView = r.view;
				rAddr = r.addr;
				return r;
			}
		}
		alloc(len);
		return rings[frame].get(ringIdx);
	}

	/** True if vertices in the layout of dFmt/dStride/dOff (offsets in the vertex) can follow the waiting draw's directly. */
	private static boolean follows(int stride, long len) {
		if (pendStride != stride || pendRing.used != pendEnd || pendEnd + len > pendRing.size) {
			return false;
		}
		for (int i = 0; i < 5; i++) {
			if (dFmt[i] != pendFmt[i] || dFmt[i] != 0 && dOff[i] != pendOff[i]) {
				return false;
			}
		}
		return true;
	}

	/** A native call for a few hundred bytes costs more than the copying. */
	private static void copy(long to, long from, long bytes) {
		if (UNSAFE != null && bytes <= 4096L) {
			UNSAFE.copyMemory(from, to, bytes);
		} else {
			Objc.memcpy(to, from, bytes);
		}
	}

	private static void append(int count, long len, long src, long bytes) {
		copy(pendRing.addr + pendEnd, src, bytes);
		pendEnd += len;
		pendRing.used = pendEnd;
		pendCount += count;
		if (TR != null) TR.println("    DRAW n=" + count + " joins the draw before"); // lunar-trace
	}

	private static final sun.misc.Unsafe UNSAFE = unsafe();
	private static final long INTS = UNSAFE != null ? UNSAFE.arrayBaseOffset(int[].class) : 0L;

	private static sun.misc.Unsafe unsafe() {
		try {
			java.lang.reflect.Field u = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			u.setAccessible(true);
			return (sun.misc.Unsafe)u.get(null);
		} catch (Exception e) {
			return null; // everything works without it, with more native calls
		}
	}

	// lunar-cpu: chests, signs and players are drawn part by part, 24 vertices each, with a matrix of their own (and at most
	// another color or light): ~700 draws a frame, each with its own uniforms. So quads are drawn with vpart (fixed.metal):
	// vmain, but the matrices and the current color, texture coordinates and normal come from a block in the frame's memory,
	// per part, and draws that differ in nothing else are one Metal draw. A block is QUADS shorts (the part of each quad),
	// then the parts. The pipelines with vpart are built in the background; until one is there, and with
	// -Dgraft.joinParts=false, its draws go the old way.
	private static final boolean JOIN_PARTS = UNSAFE != null && !"false".equals(System.getProperty("graft.joinParts"));
	private static final int QUADS = 512, PART = 176; // most quads in a block; bytes of a part, see Part in fixed.metal
	private static final int PART_BUFFER = 20; // vertex buffer index; the ones below belong to attributes and constants
	private static final int PART_RING = 1 << 20;

	/** Part blocks of one frame, in memory of their own: the vertices of a batch must stay in one piece. */
	private static final class PartRing {
		final ArrayList<Ring> bufs = new ArrayList<Ring>();
		long used; // over all bufs, PART_RING bytes each
	}

	private static final PartRing[] partRings = {new PartRing(), new PartRing(), new PartRing(), new PartRing()};
	private static int partQuads, partCount; // quads of the draw being prepared if it may use vpart; parts in the waiting draw
	private static boolean partDraw; // prepare() found the pipeline with vpart
	private static long partBuf, partOff, partBlock, partAddr, partLimit;
	private static final int[] partI = new int[PART / 4]; // the last part, in bits
	private static final float[] partPr = new float[16]; // the projection its matrix was made with

	/** True if the last part has the current matrices and the current values this layout reads; else they are put in partI. */
	private static boolean samePart() {
		float[] mv = mvStack[mvTop], pr = prStack[prTop];
		int[] v = partI;
		boolean diff = put(v, 16, mv, 16);
		for (int i = 0; i < 16; i++) {
			diff |= pr[i] != partPr[i];
			partPr[i] = pr[i];
		}
		if (diff || partCount == 0) {
			mul(tmp2, pr, mv);
			put(v, 0, tmp2, 16);
		}
		boolean col = put(v, 32, color, 4), uv0 = put(v, 36, tc0, 2), uv1 = put(v, 38, tc1, 2), nrm = put(v, 40, normal, 3);
		return !(diff || col && dFmt[COL] == 0 || uv0 && dFmt[TEX0] == 0 || uv1 && dFmt[TEX1] == 0 || nrm && dFmt[NRM] == 0);
	}

	/** Adds the draw being issued to the waiting one, as a part of its own if need be. False = it does not fit in there. */
	private static boolean joinPart(int n) {
		if (pendCount / 4 + n > QUADS || partAddr + PART > partLimit) {
			return false;
		}
		if (!samePart()) {
			addPart();
		}
		quadParts(pendCount / 4, n);
		return true;
	}

	private static void startPart(int n) {
		PartRing r = partRings[frame];
		int at = (int)(r.used & PART_RING - 1);
		if (at + QUADS * 2 + PART > PART_RING) {
			r.used += PART_RING - at;
			at = 0;
		}
		int i = (int)(r.used / PART_RING);
		if (i == r.bufs.size()) {
			r.bufs.add(new Ring(PART_RING));
		}
		Ring b = r.bufs.get(i);
		partBuf = b.buf;
		partOff = at;
		partBlock = b.addr + at;
		partAddr = partBlock + QUADS * 2;
		partLimit = b.addr + PART_RING;
		samePart();
		addPart();
		quadParts(0, n);
	}

	private static void addPart() {
		UNSAFE.copyMemory(partI, INTS, null, partAddr, PART);
		partAddr += PART;
		partCount++;
	}

	private static void quadParts(int from, int n) {
		short part = (short)(partCount - 1);
		for (int i = from; i < from + n; i++) {
			UNSAFE.putShort(partBlock + i * 2L, part);
		}
	}

	private static void bindParts() {
		partRings[frame].used += QUADS * 2 + (long)partCount * PART;
		partCount = 0;
		if (curBuf[PART_BUFFER] == partBuf) {
			objc_msgSend(renc, S_VBUF_OFFSET, partOff, (long)PART_BUFFER);
		} else {
			objc_msgSend(renc, S_VBUF, partBuf, partOff, (long)PART_BUFFER);
			curBuf[PART_BUFFER] = partBuf;
		}
	}

	/** The pipeline of the last prepare() with vpart, or 0 while it is being built. */
	private static long partPipeline() {
		int h = (int)(lastPipe * 0x9E3779B97F4A7C15L >>> 58);
		if (partKey[h] == lastPipe && (partVal[h] != 0L || partGen[h] == specBuilt)) {
			return partVal[h];
		}
		partGen[h] = specBuilt; // before the lookup, as in pipeline()
		partKey[h] = lastPipe;
		return partVal[h] = specialised(partPipelines, lastGeneral, lastVar, FIXED, lastBlend);
	}

	private static final long[] partKey = new long[64], partVal = new long[64];
	private static final int[] partGen = new int[64];
	private static final java.util.concurrent.ConcurrentHashMap<Long, Long> partPipelines = new java.util.concurrent.ConcurrentHashMap<Long, Long>();
	private static final long S_VBUF_OFFSET = sel("setVertexBufferOffset:atIndex:");
	/** Draws interleaved vertices (dFmt, dStride, dOff = offset in the vertex) from native memory; bytes = up to the last one's last attribute. */
	private static void stream(int mode, int count, int stride, long src, long bytes) {
		boolean quads = mode == 7 && (count & 3) == 0, program = Programs.current != null;
		long len = (long)count * stride;
		if (program) { // its uniforms are sent for every draw: joined only if no state was touched at all, as before
			if (pendCount != 0 && quads && dirty == 0 && prepProg == Programs.current && encFb == drawFb && pendHand == handDepth && follows(stride, len)) {
				append(count, len, src, bytes);
				return;
			}
			flushBatch();
		}
		partQuads = JOIN_PARTS && quads && !program && count <= QUADS * 4 ? count / 4 : 0;
		boolean ready = prepareDraw(program);
		partQuads = 0;
		if (!ready) {
			return;
		}
		if (pendCount != 0) {
			if (quads && follows(stride, len) && (!partDraw || joinPart(count / 4))) {
				append(count, len, src, bytes);
				return;
			}
			flushBatch();
		}
		if (partDraw) {
			startPart(count / 4);
		}
		Ring r = vertexRoom(len, stride);
		copy(rAddr + rOff, src, bytes);
		long end = rOff + len;
		for (int i = 0; i < 5; i++) {
			if (dFmt[i] != 0) {
				pendOff[i] = (int)dOff[i];
				dBuf[i] = rBuf;
				dOff[i] += rOff;
			}
			pendFmt[i] = dFmt[i];
		}
		long base = bindVertices(program);
		if (TR != null) trDraw(mode, count); // lunar-trace
		if (quads) {
			pendCount = count;
			pendBase = base;
			pendRing = r;
			pendEnd = end;
			pendStride = stride;
			pendHand = handDepth;
		} else {
			emit(mode, count, base);
		}
	}

	/** Draws interleaved vertices at addr (fmt 0 = attribute absent, uses the current value). */
	static void submit(int mode, int count, int stride, int[] fmt, int[] off, long addr) {
		if (TR != null) tr(" submit", mode, count, stride, fmt, off, rec != null ? "REC" : ""); // lunar-trace
		if (count <= 0 || fmt[POS] == 0) {
			return;
		}
		long len = (long)count * stride;
		if (rec != null) {
			ByteBuffer d = rec.data;
			int pos = (d == null ? 0 : d.position() + 3) & ~3;
			if (d == null || d.capacity() < pos + len) {
				ByteBuffer n = ByteBuffer.allocateDirect((int)Math.max(pos + len, d == null ? 65536 : d.capacity() * 2L)).order(ByteOrder.nativeOrder());
				if (d != null) {
					d.flip();
					n.put(d);
				}
				rec.data = d = n;
			}
			d.position(pos);
			d.put(Objc.wrap(addr, len));
			for (int i = 0; i < 5; i++) {
				dFmt[i] = fmt[i];
				dStride[i] = stride;
				dOff[i] = pos + off[i];
			}
			clearGeneric();
			addListDraw(mode, count);
			return;
		}
		if (count == 4 && mode == 7 && drawFb == 0 && WINDOW_DIRECT && windowCopy(stride, fmt, off, addr)) {
			return; // lunar-window
		}
		for (int i = 0; i < 5; i++) {
			dFmt[i] = fmt[i];
			dStride[i] = stride;
			dOff[i] = off[i];
		}
		clearGeneric();
		stream(mode, count, stride, addr, len);
	}

	private static void drawArraysImpl(int mode, int first, int count) {
		if (count <= 0) {
			return;
		}
		if (rec != null) {
			dGeneric = true;
			if (gatherArrays(first, count, rec)) {
				addListDraw(mode, count);
			}
			return;
		}
		if (Programs.current == null && streamArrays(mode, first, count)) {
			return;
		}
		flushBatch();
		dGeneric = true;
		if (gatherArrays(first, count, null)) {
			draw(mode, count);
		}
	}

	// Pipeline/state caches.
	private static final long[] depthStates = new long[32];
	private static long curPipe, curDepthState;
	private static final long[] curTex = new long[2], curSamp = new long[2], curBuf = new long[32], curOff = new long[32];
	private static int curCull, curVx, curVy, curVw, curVh, curSx, curSy, curSw, curSh;
	private static float curBiasU, curBiasF;
	private static long quadIdx, fanIdx;
	private static int quadCap, fanCap;
	private static final IntBuffer vuB = ByteBuffer.allocateDirect(352).order(ByteOrder.nativeOrder()).asIntBuffer(), fuB = ByteBuffer.allocateDirect(112).order(ByteOrder.nativeOrder()).asIntBuffer();
	private static final ByteBuffer cstB = ByteBuffer.allocateDirect(80).order(ByteOrder.nativeOrder());
	private static final long vu = Objc.address(vuB), fu = Objc.address(fuB), cst = Objc.address(cstB);
	// lunar-cpu: the bits of the vertex and fragment uniforms and of the attribute constants the encoder has (valid if *Sent)
	private static final int[] vuI = new int[88], fuI = new int[28], cstI = new int[20];
	private static final float[] sentPr = new float[16];
	private static boolean vuSent, fuSent, cstSent;
	private static Programs.Program prepProg;
	private static int curBlend;

	/** Nothing the encoder was given counts any more (a new encoder, or the other of fixed function and program). */
	private static void resync() {
		dirty = D_ALL;
		vuSent = fuSent = cstSent = false;
	}

	private static int blendFactor(int gl) {
		switch (gl) {
			case 0: return 0;
			case 1: return 1;
			case 0x300: return 2;
			case 0x301: return 3;
			case 0x302: return 4;
			case 0x303: return 5;
			case 0x306: return 6;
			case 0x307: return 7;
			case 0x304: return 8;
			case 0x305: return 9;
			case 0x308: return 10;
			case 0x8001: return 11;
			case 0x8002: return 12;
			case 0x8003: return 13;
			case 0x8004: return 14;
			default: return 1;
		}
	}

	/** Encoded blend state (as in pipeline keys) for GL factors with GL_FUNC_ADD; used for pack blend.<program> overrides. */
	public static int blendState(int srcRgb, int dstRgb, int srcA, int dstA) {
		return 1 | blendFactor(srcRgb) << 1 | blendFactor(dstRgb) << 5 | blendFactor(srcA) << 9 | blendFactor(dstA) << 13;
	}

	private static int blendOp(int gl) {
		switch (gl) {
			case 0x800A: return 1;
			case 0x800B: return 2;
			case 0x8007: return 3;
			case 0x8008: return 4;
			default: return 0;
		}
	}

	// Draw kinds for pipeline(): fixed-function arrays, native terrain (28- or 56-byte chunk vertices).
	private static final int FIXED = 0, TERRAIN = 1;
	private static final HashMap<Long, Long> fixedPipelines = new HashMap<Long, Long>();
	// lunar-cpu: fixed function pipelines by number: blend 20 bits, color mask 4, kind 1, layout (or terrain stride) 12, pass
	// formats 12. Layouts and pass formats are numbered as they appear; the last few keys are found without the map.
	private static final ArrayList<int[]> keyLayouts = new ArrayList<int[]>(), keyPasses = new ArrayList<int[]>();
	private static final int[] keyLayout = new int[10], keyPass = new int[9];
	private static final long[] recentKey = new long[256], recentPipe = new long[256];
	private static int keyPassGen = -1, keyPassId;

	private static int number(ArrayList<int[]> known, int[] v) {
		for (int i = 0, n = known.size(); i < n; i++) {
			if (java.util.Arrays.equals(known.get(i), v)) {
				return i;
			}
		}
		known.add(v.clone());
		return known.size() - 1;
	}

	private static long fixedPipeline(int kind, int blend) {
		if (keyPassGen != encGen) {
			for (int k = 0; k < 8; k++) {
				keyPass[k] = k < encColors ? encFormats[k] + 1 : 0;
			}
			keyPass[8] = encDepth ? 1 : 0;
			keyPassId = number(keyPasses, keyPass);
			keyPassGen = encGen;
		}
		int layout = terrainStride;
		if (kind != TERRAIN) {
			for (int i = 0; i < 5; i++) {
				keyLayout[i] = dFmt[i];
				keyLayout[5 + i] = dFmt[i] != 0 ? dStride[i] : 0;
			}
			layout = number(keyLayouts, keyLayout);
		}
		long k = 1L << 62 | blend | (long)st.colorMask << 20 | (long)kind << 24 | (long)layout << 25 | (long)keyPassId << 45;
		int h = (int)(k * 0x9E3779B97F4A7C15L >>> 56);
		if (recentKey[h] == k) {
			return recentPipe[h];
		}
		Long p = fixedPipelines.get(k);
		if (p == null) {
			fixedPipelines.put(k, p = buildPipeline(blend, st.colorMask, kind, false, kind == TERRAIN ? tvfn : vfn, ffn, null, encFormats, encColors, encDepth, dFmt, dStride, terrainStride));
		}
		recentKey[h] = k;
		recentPipe[h] = p;
		return p;
	}

	private static final StringBuilder key = new StringBuilder();
	private static int terrainStride = 28;

	private static int lastKind = -1, lastBlend, lastMask, lastTerrainStride, encGen, lastEncGen = -1;
	private static Programs.Program lastProg;
	private static long lastPipe, lastGeneral;

	/** A relinked program keeps its identity, so the one-entry cache must not hand back its old pipeline. */
	static void forgetPipeline() {
		lastPipe = 0L;
	}
	private static final int[] lastFmt = new int[SLOTS], lastStride = new int[SLOTS];

	/** The pipeline state for the next draw; consecutive draws with the same state skip the key lookup (no allocation). */
	private static long pipeline(int kind) {
		Programs.Program prog = Programs.current;
		if ((dirty & D_PIPE) != 0) {
			dirty &= ~D_PIPE;
			curBlend = st.blend ? 1 | blendFactor(st.srcRgb) << 1 | blendFactor(st.dstRgb) << 5 | blendFactor(st.srcA) << 9 | blendFactor(st.dstA) << 13 | blendOp(st.blendEq) << 17 : 0;
		}
		int blend = prog != null && prog.blend >= 0 ? prog.blend : curBlend;
		int slots = prog != null ? SLOTS : 5, var = prog == null && blend == 0 && SPECIALISE ? variant(kind) : 0; // lunar-gpu
		if (lastPipe != 0L && var == lastVar && (var == 0 || lastSpecBuilt == specBuilt) && kind == lastKind && prog == lastProg && blend == lastBlend && st.colorMask == lastMask && encGen == lastEncGen
			&& (kind == TERRAIN ? terrainStride == lastTerrainStride : sameLayout(slots))) {
			return lastPipe;
		}
		long p;
		if (prog == null) {
			p = fixedPipeline(kind, blend);
		} else {
			String k = pipelineKey(key, kind, blend, st.colorMask, encDepth, encFormats, encColors, slots, dFmt, dStride, terrainStride);
			Long found = prog.pipelines.get(k);
			if (found == null) {
				prog.pipelines.put(k, found = buildPipeline(blend, st.colorMask, kind, true, prog.vertexFn, prog.fragmentFn, prog.attachBlend, encFormats, encColors,
					encDepth, dFmt, dStride, terrainStride));
			}
			p = found;
		}
		lastVar = var;
		lastGeneral = p;
		if (var != 0) {
			lastSpecBuilt = specBuilt; // read before the lookup: a build that finishes in between is found on the next draw
			long sp = p != 0L ? specialised(specPipelines, p, var, kind, blend) : 0L;
			p = sp != 0L ? sp : p;
		}
		lastKind = kind;
		lastProg = prog;
		lastBlend = blend;
		lastMask = st.colorMask;
		lastEncGen = encGen;
		lastTerrainStride = terrainStride;
		System.arraycopy(dFmt, 0, lastFmt, 0, SLOTS);
		System.arraycopy(dStride, 0, lastStride, 0, SLOTS);
		lastPipe = p;
		return p;
	}

	// lunar-gpu: fmain decides texture units, texenv, alpha function and fog by uniform branches for every fragment. fspec is
	// the same code with those fixed per pipeline. A state seen for the first time draws with the general pipeline and its
	// own one is built on a thread of its own, so no draw waits for the compiler; both give the same pixels to the bit.
	// Only without blending: the compiler joins the blend equation with the shader's last steps, which rounds differently.
	private static final boolean SPECIALISE = !"false".equals(System.getProperty("graft.specialise"));
	private static final java.util.concurrent.ConcurrentHashMap<Long, Long> specPipelines = new java.util.concurrent.ConcurrentHashMap<Long, Long>(); // by general pipeline and variant
	private static final java.util.concurrent.LinkedBlockingQueue<Runnable> specQueue = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
	private static final HashMap<Integer, Long> specFunctions = new HashMap<Integer, Long>(); // specThread only
	private static volatile int specBuilt;
	private static volatile Thread specThread;
	private static int lastVar, lastSpecBuilt;

	private static int envCode(int u) {
		switch (st.env[u]) { // as texenv in fixed.metal
			case 0x1E01: return 0;
			case 0x2101: return 1;
			case 0x8570: return st.comb[u] == 0x8575 ? 2 : 3;
			default: return 3;
		}
	}

	private static final boolean HSR = !"false".equals(System.getProperty("graft.hiddenTerrain"));

	/** FKEY of fspec (fixed.metal) for the current state, with bit 16 set; 0 = draw with the general pipeline. */
	private static int variant(int kind) {
		// Unit 2 and GL_ADD are rare, and there the compiler joins steps that fmain rounds one by one: not the same bits.
		if (texOn(2) != null || st.env[0] == 0x0104 || st.env[1] == 0x0104) {
			return 0;
		}
		int v = 1 << 16;
		if (texOn(0) != null) {
			v |= 1 | envCode(0) << 2;
		}
		if (texOn(1) != null) {
			v |= 2 | envCode(1) << 4;
		}
		int af = st.alphaTest ? st.alphaFunc - 0x200 : 7;
		v |= (af >= 0 && af < 7 ? af : 7) << 6;
		if (HSR && kind == TERRAIN && !st.alphaTest && !st.blend) {
			v |= 1 << 11; // lunar-hidden: no discard at all, so the GPU can leave out what is hidden before shading it
		}
		int fm = st.fog ? st.fogMode : 0;
		return v | (fm == 0 ? 0 : fm == 0x2601 ? 1 : fm == 0x0800 ? 2 : 3) << 9;
	}

	/**
	 * The pipeline for this state with fspec, or 0 while it is being built (or if it cannot be). In partPipelines: with vpart,
	 * and with fmain if var is 0.
	 */
	private static long specialised(final java.util.concurrent.ConcurrentHashMap<Long, Long> pipes, long general, final int var, final int kind, final int blend) {
		final Long k = general << 17 | var; // user-space pointers have 47 bits, var has 17
		Long p = pipes.get(k);
		if (p != null) {
			return p;
		}
		pipes.put(k, 0L);
		final int mask = st.colorMask, colors = encColors, stride = terrainStride;
		final boolean depth = encDepth;
		final int[] formats = encFormats.clone(), fmt = dFmt.clone(), strides = dStride.clone();
		specQueue.add(new Runnable() {
			public void run() {
				boolean part = pipes == partPipelines;
				long vert = kind == TERRAIN ? tvfn : part ? specFunction("vpart", 1, (fmt[COL] != 0 ? 1 : 0) | (fmt[TEX0] != 0 ? 2 : 0) | (fmt[TEX1] != 0 ? 4 : 0) | (fmt[NRM] != 0 ? 8 : 0)) : vfn;
				long fn = var == 0 ? ffn : specFunction("fspec", 0, var & 0xFFFF);
				long built = fn == 0L || vert == 0L ? 0L : buildPipeline(blend, mask, kind, false, vert, fn, null, formats, colors, depth, fmt, strides, stride);
				if (built != 0L) {
					pipes.put(k, built);
					specBuilt++; // only this thread writes it
				}
			}
		});
		if (specThread == null) {
			Thread t = new Thread("Graft pipelines") {
				public void run() {
					while (true) {
						try {
							Runnable r = specQueue.take();
							long pool = Objc.objc_autoreleasePoolPush();
							try {
								r.run();
							} finally {
								Objc.objc_autoreleasePoolPop(pool);
							}
						} catch (Throwable e) {
							LOG.warn("Graft: specialised pipeline not built", e); // the general one stays in use
						}
					}
				}
			};
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY);
			specThread = t;
			t.start();
		}
		return 0L;
	}

	/** A function of fixed.metal with its function constant set (specThread only); 0 if it cannot be built. */
	private static long specFunction(String name, int index, int value) {
		int k = index << 16 | value;
		Long fn = specFunctions.get(k);
		if (fn == null) {
			long values = send(send(cls("MTLFunctionConstantValues"), "alloc"), "init");
			ByteBuffer v = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()), err = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
			v.putInt(0, value);
			objc_msgSend(values, sel("setConstantValue:type:atIndex:"), Objc.address(v), 29L, (long)index); // MTLDataTypeInt
			fn = objc_msgSend(fixedLib, sel("newFunctionWithName:constantValues:error:"), nsString(name), values, Objc.address(err));
			send(values, "release");
			specFunctions.put(k, fn);
			if (fn == 0L) {
				LOG.warn("Graft: no specialised shader {} {}: {}", name, Integer.toHexString(value), string(send(err.getLong(0), "localizedDescription")));
			}
		}
		return fn;
	}

	private static boolean sameLayout(int slots) {
		for (int i = 0; i < slots; i++) {
			if (dFmt[i] != lastFmt[i] || dFmt[i] != 0 && dStride[i] != lastStride[i]) {
				return false;
			}
		}
		return true;
	}

	private static String pipelineKey(StringBuilder key, int kind, int blend, int colorMask, boolean depth, int[] formats, int colors, int slots, int[] fmt,
		int[] stride, int terrainStride) {
		key.setLength(0);
		key.append(kind).append(':').append(blend).append(':').append(colorMask).append(':').append(depth ? 'd' : '-');
		for (int k = 0; k < colors; k++) {
			key.append(',').append(formats[k]);
		}
		key.append('|');
		if (kind == TERRAIN) {
			key.append(terrainStride);
		} else {
			for (int i = 0; i < slots; i++) {
				key.append(fmt[i]).append('/').append(fmt[i] != 0 ? stride[i] : 0).append(' ');
			}
		}
		return key.toString();
	}

	/**
	 * Shader-pack prewarm, on the loader thread: builds the pipeline state a program's draws will need into {@code into}
	 * (key -> pipeline; {@link Programs#addPipelines} installs them). terrain = chunk draws in the 56-byte layout, else the
	 * full-screen quad of deferred/composite/final passes. Formats are GL internal formats of the pass's color targets.
	 */
	public static void prewarm(long[] fns, int blend, int[] attachBlend, boolean terrain, int[] internalFormats, boolean depth, java.util.Map<String, Long> into) {
		int[] formats = new int[internalFormats.length], fmt = new int[SLOTS], stride = new int[SLOTS];
		for (int k = 0; k < formats.length; k++) {
			formats[k] = internalFormats[k] == 0 ? BGRA8 : pixelFormat(internalFormats[k]);
		}
		for (int i = 0; i < 5; i++) {
			fmt[i] = IMM_FMT[i];
			stride[i] = 36;
		}
		int kind = terrain ? TERRAIN : FIXED;
		String k = pipelineKey(new StringBuilder(), kind, blend, 15, depth, formats, formats.length, SLOTS, fmt, stride, 56);
		if (into.containsKey(k)) {
			return;
		}
		long pool = Objc.objc_autoreleasePoolPush();
		try {
			long p = buildPipeline(blend, 15, kind, true, fns[0], fns[1], attachBlend, formats, formats.length, depth, fmt, stride, 56);
			if (p != 0L) {
				into.put(k, p);
			}
		} finally {
			Objc.objc_autoreleasePoolPop(pool);
		}
	}

	private static long buildPipeline(int blend, int colorMask, int kind, boolean program, long vertexFn, long fragmentFn, int[] attachBlend,
		int[] formats, int colors, boolean depth, int[] fmt, int[] stride, int terrainStride) {
		long vd = send(cls("MTLVertexDescriptor"), "vertexDescriptor");
		long attrs = send(vd, "attributes"), layouts = send(vd, "layouts");
		int slots = program ? SLOTS : 5, constBuffer = program ? 17 : 6;
		boolean[] set = new boolean[SLOTS];
		if (kind == TERRAIN) { // chunk vertices in buffer 1: pos, color, uv, lightmap (+ normal, mc_midTexCoord, at_tangent, mc_Entity)
			long[][] layout = terrainStride == 56
				? new long[][] {{0, 30, 0}, {1, 9, 12}, {2, 29, 16}, {3, 16, 24}, {4, 11, 28}, {11, 29, 32}, {12, 18, 40}, {10, 17, 48}}
				: new long[][] {{0, 30, 0}, {1, 9, 12}, {2, 29, 16}, {3, 16, 24}};
			for (long[] e : layout) {
				if (e[0] >= slots) {
					continue;
				}
				long a = send(attrs, "objectAtIndexedSubscript:", e[0]);
				send(a, "setFormat:", e[1]);
				send(a, "setOffset:", e[2]);
				send(a, "setBufferIndex:", 1L);
				set[(int)e[0]] = true;
			}
			long l = send(layouts, "objectAtIndexedSubscript:", 1L);
			send(l, "setStride:", terrainStride);
			send(l, "setStepFunction:", 1L);
		} else {
			for (int i = 0; i < slots; i++) {
				if (fmt[i] != 0) {
					long a = send(attrs, "objectAtIndexedSubscript:", i);
					send(a, "setFormat:", fmt[i]);
					send(a, "setOffset:", 0L);
					send(a, "setBufferIndex:", 1L + i);
					long l = send(layouts, "objectAtIndexedSubscript:", 1L + i);
					send(l, "setStride:", stride[i]);
					send(l, "setStepFunction:", 1L);
					set[i] = true;
				}
			}
		}
		boolean constants = false;
		if (kind != TERRAIN || program) {
			for (int i = 0; i < slots; i++) {
				if (!set[i]) { // absent attribute: a float4 from the constants buffer (current color/normal/texcoords)
					long a = send(attrs, "objectAtIndexedSubscript:", i);
					send(a, "setFormat:", 31L);
					send(a, "setOffset:", i * 16L);
					send(a, "setBufferIndex:", constBuffer);
					constants = true;
				}
			}
		}
		if (constants) {
			long l = send(layouts, "objectAtIndexedSubscript:", constBuffer);
			send(l, "setStride:", slots * 16L);
			send(l, "setStepFunction:", 0L);
			send(l, "setStepRate:", 0L);
		}
		long pd = send(send(cls("MTLRenderPipelineDescriptor"), "alloc"), "init");
		send(pd, "setVertexFunction:", vertexFn);
		send(pd, "setFragmentFunction:", fragmentFn);
		send(pd, "setVertexDescriptor:", vd);
		long mask = ((colorMask & 1) != 0 ? 8 : 0) | ((colorMask & 2) != 0 ? 4 : 0) | ((colorMask & 4) != 0 ? 2 : 0) | ((colorMask & 8) != 0 ? 1 : 0);
		long cas = send(pd, "colorAttachments");
		for (int k = 0; k < colors; k++) {
			if (formats[k] == 0) {
				continue;
			}
			long ca = send(cas, "objectAtIndexedSubscript:", k);
			send(ca, "setPixelFormat:", formats[k]);
			send(ca, "setWriteMask:", mask);
			int bl = attachBlend != null && k < attachBlend.length && attachBlend[k] >= 0 ? attachBlend[k] : blend;
			if ((bl & 1) != 0) {
				send(ca, "setBlendingEnabled:", 1L);
				send(ca, "setSourceRGBBlendFactor:", bl >> 1 & 15);
				send(ca, "setDestinationRGBBlendFactor:", bl >> 5 & 15);
				send(ca, "setSourceAlphaBlendFactor:", bl >> 9 & 15);
				send(ca, "setDestinationAlphaBlendFactor:", bl >> 13 & 15);
				send(ca, "setRgbBlendOperation:", bl >> 17 & 7);
				send(ca, "setAlphaBlendOperation:", bl >> 17 & 7);
			}
		}
		if (depth) {
			send(pd, "setDepthAttachmentPixelFormat:", DEPTH32F);
		}
		return newPipeline(pd);
	}

	/** Compiles one MSL stage and returns its (retained) function, or 0 with the error logged. */
	static long metalFunction(String msl, String entry) {
		ByteBuffer err = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
		long lib = objc_msgSend(device, sel("newLibraryWithSource:options:error:"), nsString(msl), 0L, Objc.address(err));
		if (lib == 0L) {
			LOG.warn("Graft: Metal rejected a translated shader: {}", string(send(err.getLong(0), "localizedDescription")));
			return 0L;
		}
		long fn = send(lib, "newFunctionWithName:", nsString(entry));
		send(lib, "release");
		return fn;
	}

	static void releaseObject(long obj) {
		if (obj != 0L) {
			send(obj, "release");
		}
	}

	private static long depthState() {
		return depthState(st.depthTest ? 1 | (st.depthFunc & 7) << 1 | (st.depthMask ? 16 : 0) : 0);
	}

	/** key: 0 = no depth test, else 1 | compare function << 1 | 16 for depth writes. */
	private static long depthState(int key) {
		long d = depthStates[key];
		if (d == 0L) {
			long desc = send(send(cls("MTLDepthStencilDescriptor"), "alloc"), "init");
			send(desc, "setDepthCompareFunction:", key != 0 ? key >> 1 & 7 : 7L);
			send(desc, "setDepthWriteEnabled:", (key & 16) != 0 ? 1L : 0L);
			depthStates[key] = d = send(device, "newDepthStencilStateWithDescriptor:", desc);
			send(desc, "release");
		}
		return d;
	}

	private static long indexBuffer(boolean quads, int count) {
		if (quads ? count > quadCap : count > fanCap) {
			int cap = Math.max(4096, Integer.highestOneBit(count) << 1);
			int tris = quads ? cap / 4 * 2 : cap - 2;
			IntBuffer ib = ByteBuffer.allocateDirect(tris * 12).order(ByteOrder.nativeOrder()).asIntBuffer();
			if (quads) {
				for (int q = 0; q < cap / 4; q++) {
					int b = q * 4;
					ib.put(b).put(b + 1).put(b + 2).put(b).put(b + 2).put(b + 3);
				}
			} else {
				for (int i = 1; i < cap - 1; i++) {
					ib.put(0).put(i).put(i + 1);
				}
			}
			ib.flip();
			long buf = objc_msgSend(device, sel("newBufferWithBytes:length:options:"), address(ib), tris * 12L, 0L);
			if (quads) {
				if (quadIdx != 0L) {
					send(quadIdx, "release");
				}
				quadIdx = buf;
				quadCap = cap;
			} else {
				if (fanIdx != 0L) {
					send(fanIdx, "release");
				}
				fanIdx = buf;
				fanCap = cap;
			}
		}
		return quads ? quadIdx : fanIdx;
	}

	/** Writes floats into a bit image of a uniform block; true if any bit is new. */
	private static boolean put(int[] to, int at, float[] v, int n) {
		int diff = 0;
		for (int i = 0; i < n; i++) {
			int b = Float.floatToRawIntBits(v[i]);
			diff |= to[at + i] ^ b;
			to[at + i] = b;
		}
		return diff != 0;
	}

	private static boolean put(int[] to, int at, int bits) {
		boolean diff = to[at] != bits;
		to[at] = bits;
		return diff;
	}

	private static boolean put(int[] to, int at, float v) {
		return put(to, at, Float.floatToRawIntBits(v));
	}

	/** The enabled texture with storage on a fixed-function unit, or null. */
	private static Tex texOn(int u) {
		Tex t = st.tex2d[u] ? textures.get(bound[u]) : null;
		return t != null && t.mtl != 0L ? t : null;
	}

	/** Depth state, culling, viewport, scissor, depth bias. False = the scissor rectangle is empty. */
	private static boolean dynamicState(long e) {
		long ds = depthState();
		if (ds != curDepthState) {
			chg();
			objc_msgSend(e, S_DEPTH_STATE, ds);
			curDepthState = ds;
		}
		int cull = st.cull ? st.cullFace == 0x404 ? 1 : st.cullFace == 0x405 ? 2 : 0 : 0;
		if (cull != curCull) {
			chg();
			objc_msgSend(e, S_CULL, cull);
			curCull = cull;
		}
		float vs = encFb == SCALED_FB ? scaledFactor : 1f;
		int pvx = Math.round(vx * vs), pvy = Math.round(vy * vs), pvw = Math.round(vw * vs), pvh = Math.round(vh * vs);
		if (pvx != curVx || pvy != curVy || pvw != curVw || pvh != curVh) {
			chg();
			Objc.viewport(e, pvx, pvy, pvw, pvh);
			curVx = pvx;
			curVy = pvy;
			curVw = pvw;
			curVh = pvh;
		}
		int x0 = 0, y0 = 0, x1 = encW, y1 = encH;
		if (st.scissorTest) {
			x0 = Math.max(0, Math.round(sx * vs));
			y0 = Math.max(0, Math.round(sy * vs));
			x1 = Math.min(encW, Math.round((sx + sw) * vs));
			y1 = Math.min(encH, Math.round((sy + sh) * vs));
			if (x1 <= x0 || y1 <= y0) {
				return false;
			}
		}
		if (x0 != curSx || y0 != curSy || x1 - x0 != curSw || y1 - y0 != curSh) {
			chg();
			Objc.scissor(e, x0, y0, x1 - x0, y1 - y0);
			curSx = x0;
			curSy = y0;
			curSw = x1 - x0;
			curSh = y1 - y0;
		}
		float bu = st.polyOffset ? st.polyUnits : 0, bf = st.polyOffset ? st.polyFactor : 0;
		if (bu != curBiasU || bf != curBiasF) {
			chg();
			objc_msgSend(e, S_BIAS, bu, bf, 0f);
			curBiasU = bu;
			curBiasF = bf;
		}
		return true;
	}

	/**
	 * Pass, pipeline, fixed-function state, uniforms and textures for the next draw. Only groups marked in dirty are looked at,
	 * and only what differs from the encoder's state is sent (after chg()).
	 */
	private static boolean prepare(int kind) {
		if (encFb != drawFb || renc == 0L) {
			if (!beginPass(false, false)) {
				return false;
			}
		}
		if (prepProg != Programs.current) {
			prepProg = Programs.current;
			resync();
		}
		long e = renc;
		long p = pipeline(kind);
		if (p == 0L) {
			return false;
		}
		partDraw = false;
		if (partQuads != 0) {
			long pp = partPipeline();
			if (pp != 0L) {
				p = pp;
				partDraw = true;
			}
		}
		if (p != curPipe) {
			chg();
			objc_msgSend(e, S_RENDER_PIPELINE, p);
			curPipe = p;
		}
		if ((dirty & D_DYN) != 0) {
			if (!dynamicState(e)) {
				return false;
			}
			dirty &= ~D_DYN;
		}
		if (Programs.current != null) {
			chg();
			prepareProgram(e, Programs.current);
			return true;
		}
		if ((dirty & (D_FS | D_TEX)) != 0) {
			fragmentUniforms(e, dirty);
			dirty &= ~(D_FS | D_TEX);
		}
		if (partDraw) {
			sharedUniforms(e);
			return true;
		}
		if ((dirty & (D_XF | D_PT | D_VS)) != 0) {
			vertexUniforms(e, dirty);
			dirty &= ~(D_XF | D_PT | D_VS);
		}
		return true;
	}

	private static void vertexUniforms(long e, int d) {
		boolean diff = !vuSent;
		int[] v = vuI;
		if ((d & (D_XF | D_PT)) != 0) {
			float[] mv = mvStack[mvTop], pr = prStack[prTop];
			boolean m = put(v, 16, mv, 16) | !vuSent;
			for (int i = 0; i < 16; i++) {
				m |= pr[i] != sentPr[i];
				sentPr[i] = pr[i];
			}
			if (m) {
				mul(tmp2, pr, mv);
				put(v, 0, tmp2, 16);
				diff = true;
			}
			if ((d & D_PT) != 0) {
				diff |= put(v, 32, texStack[0][texTop[0]], 16);
				diff |= put(v, 48, texStack[1][texTop[1]], 16);
			}
		}
		if ((d & D_VS) != 0 && !lightsSent()) {
			System.arraycopy(lightI, 0, v, 64, 22);
			diff = true;
		}
		if (diff) {
			chg();
			((Buffer)vuB).clear();
			vuB.put(v, 0, 88);
			objc_msgSend(e, S_VBYTES, vu, 352L, 0L);
			vuSent = true;
		}
	}

	/** What vpart reads from the vertex uniforms: texture matrices, lighting, point size. The other values are per part. */
	private static void sharedUniforms(long e) {
		int d = dirty;
		if ((d & (D_PT | D_VS)) == 0) {
			return;
		}
		if ((d & D_PT) != 0 && !(same(vuI, 32, texStack[0][texTop[0]], 16) && same(vuI, 48, texStack[1][texTop[1]], 16)) || (d & D_VS) != 0 && !lightsSent()
				|| !vuSent) {
			vertexUniforms(e, d | D_XF);
			dirty &= ~(D_XF | D_PT | D_VS);
		} else {
			dirty = d & ~(D_PT | D_VS) | D_XF; // the projection still has to be compared for a draw with vmain
		}
	}

	private static final int[] lightI = new int[22];

	/** Works out lighting and point size (ints 64-85 of the vertex uniforms) into lightI; true if the encoder has these. */
	private static boolean lightsSent() {
		int[] v = lightI;
		put(v, 0, st.l0dir, 4);
		put(v, 4, st.l1dir, 4);
		for (int i = 0; i < 4; i++) {
			put(v, 8 + i, st.l0diff[i] * (st.light0 ? 1f : 0f));
			put(v, 12 + i, st.l1diff[i] * (st.light1 ? 1f : 0f));
			put(v, 16 + i, st.modelAmb[i] + (st.light0 ? st.l0amb[i] : 0) + (st.light1 ? st.l1amb[i] : 0));
		}
		v[20] = st.lighting ? 1 : 0;
		put(v, 21, st.pointSize);
		int diff = 0;
		for (int i = 0; i < 22; i++) {
			diff |= v[i] ^ vuI[64 + i];
		}
		return diff == 0;
	}

	private static void fragmentUniforms(long e, int d) {
		boolean diff = !fuSent;
		int[] f = fuI;
		Tex t0 = texOn(0), t1 = texOn(1);
		diff |= put(f, 8, t0 != null ? 1 : 0) | put(f, 9, t1 != null ? 1 : 0) | put(f, 24, texOn(2) != null ? 1 : 0);
		if ((d & D_FS) != 0) {
			diff |= put(f, 0, st.fogColor, 4) | put(f, 4, st.fogStart) | put(f, 5, st.fogEnd) | put(f, 6, st.fogDensity) | put(f, 7, st.fog ? st.fogMode : 0);
			diff |= put(f, 10, st.alphaTest ? st.alphaFunc : 0) | put(f, 11, st.alphaRef) | put(f, 12, st.env[0]) | put(f, 13, st.env[1])
				| put(f, 14, st.comb[0]) | put(f, 15, st.comb[1]) | put(f, 16, st.envColor[0], 4) | put(f, 20, st.envColor[1], 4);
		}
		if (diff) {
			chg();
			((Buffer)fuB).clear();
			fuB.put(f, 0, 28);
			objc_msgSend(e, S_FBYTES, fu, 112L, 0L);
			fuSent = true;
		}
		for (int u = 0; u < 2; u++) {
			Tex t = u == 0 ? t0 : t1;
			long mtl = t != null ? t.mtl : white, samp = t != null ? sampler(t) : sampler(DEFAULT_TEX);
			if (mtl != curTex[u]) {
				chg();
				objc_msgSend(e, S_FTEX, mtl, u);
				curTex[u] = mtl;
				if (t != null) { // lunar-park
					t.readPass = passId;
					if (heldOld) {
						readsHeld(mtl);
					}
					if (parkEnc != 0L && mtl == parkColor) {
						unpark(); // reads what the parked pass drew: that goes first after all
					}
				}
			}
			if (samp != curSamp[u]) {
				chg();
				objc_msgSend(e, S_FSAMP, samp, u);
				curSamp[u] = samp;
			}
			curProgTex[u] = curProgSamp[u] = -1L;
		}
	}

	private static final long S_VBUF_FRAG = sel("setFragmentBuffer:offset:atIndex:"), S_VTEX = sel("setVertexTexture:atIndex:"),
		S_VSAMP = sel("setVertexSamplerState:atIndex:");
	private static final long[] curProgTex = new long[32], curProgSamp = new long[32];
	private static long zeroOffsets, whiteDepth;
	private static final float[] inv = new float[16], nrm = new float[9], handPr = new float[16];
	/** Scale of clip-space z for shader programs (the shader-pack hand pass sets MC_HAND_DEPTH); 1 = off. */
	public static float handDepth = 1f;

	/** mc_Uniforms (pack values + compatibility built-ins from GL state) and the program's samplers. */
	private static final java.util.HashSet<Integer> dumpedUniforms = new java.util.HashSet<Integer>();

	private static void prepareProgram(long e, Programs.Program p) {
		if (DUMP_FRAME >= 0 && frameNumber == DUMP_FRAME && dumpedUniforms.add(p.id)) {
			StringBuilder b = new StringBuilder();
			for (MetalGlsl.Member m : p.linked.members) {
				if (m.offset < 0 || m.name.startsWith("mc_")) {
					continue;
				}
				b.append(m.name).append('=');
				int n = m.type.startsWith("mat") ? 0 : m.type.endsWith("2") ? 2 : m.type.endsWith("3") ? 3 : m.type.endsWith("4") ? 4 : 1;
				for (int c = 0; c < n; c++) {
					b.append(m.type.startsWith("i") || m.type.equals("int") || m.type.equals("bool") ? String.valueOf(p.block.getInt(m.offset + c * 4))
						: String.valueOf(p.block.getFloat(m.offset + c * 4))).append(c + 1 < n ? "," : "");
				}
				b.append(' ');
			}
			LOG.info("Graft: uniforms of program {}: {}", p.id, b);
		}
		progPass = passId; // lunar-park: what it samples is not tracked
		if (heldOld) {
			sendHeld();
		}
		unpark();
		int size = p.block.capacity();
		alloc(size);
		ByteBuffer v = rView;
		int base = (int)rOff;
		Objc.memcpy(rAddr + rOff, p.blockAddr, size);
		int[] b = p.builtins;
		float[] mv = mvStack[mvTop], pr = prStack[prTop];
		if (handDepth != 1f) { // shader-pack hand: depth squeezed towards the near plane (MC_HAND_DEPTH)
			System.arraycopy(pr, 0, handPr, 0, 16);
			for (int i = 2; i < 16; i += 4) {
				handPr[i] *= handDepth;
			}
			pr = handPr;
		}
		mul(tmp2, pr, mv);
		putMatAt(v, base, b[0], mv);
		putMatAt(v, base, b[1], pr);
		putMatAt(v, base, b[2], tmp2);
		if (b[3] >= 0 && invert(mv, inv)) {
			putMatAt(v, base, b[3], inv);
		}
		if (b[4] >= 0 && invert(pr, inv)) {
			putMatAt(v, base, b[4], inv);
		}
		if (b[5] >= 0 && invert(tmp2, inv)) {
			putMatAt(v, base, b[5], inv);
		}
		if (b[6] >= 0 && invert(mv, inv)) { // normal matrix: transpose of the inverse upper 3x3, as three vec4 columns
			for (int c = 0; c < 3; c++) {
				for (int r = 0; r < 3; r++) {
					v.putFloat(base + b[6] + c * 16 + r * 4, inv[r * 4 + c]);
				}
			}
		}
		if (b[7] >= 0) {
			for (int u = 0; u < 4; u++) {
				putMatAt(v, base, b[7] + u * 64, texStack[u][texTop[u]]);
			}
		}
		if (b[8] >= 0) {
			for (int i = 0; i < 4; i++) {
				v.putFloat(base + b[8] + i * 4, st.fogColor[i]);
			}
		}
		if (b[9] >= 0) {
			v.putFloat(base + b[9], st.fogDensity).putFloat(base + b[9] + 4, st.fogStart).putFloat(base + b[9] + 8, st.fogEnd)
				.putFloat(base + b[9] + 12, st.fogEnd != st.fogStart ? 1 / (st.fogEnd - st.fogStart) : 0);
		}
		if (b[10] >= 0) {
			v.putInt(base + b[10], p.alphaFunc >= 0 ? p.alphaFunc : st.alphaTest ? st.alphaFunc : 0);
		}
		if (b[11] >= 0) {
			v.putFloat(base + b[11], p.alphaFunc >= 0 ? p.alphaRef : st.alphaRef);
		}
		objc_msgSend(e, S_VBUF, rBuf, rOff, 28L);
		objc_msgSend(e, S_VBUF_FRAG, rBuf, rOff, 28L);
		curBuf[28] = -1L;
		if (zeroOffsets == 0L) {
			zeroOffsets = objc_msgSend(device, sel("newBufferWithLength:options:"), 16L, 0L);
			whiteDepth = newTexture(1, 1, 1, DEPTH32F);
		}
		if (curBuf[29] != zeroOffsets) {
			objc_msgSend(e, S_VBUF, zeroOffsets, 0L, 29L);
			curBuf[29] = zeroOffsets;
		}
		for (int i = 0; i < p.units.length && i < curProgTex.length; i++) {
			int unitIndex = p.units[i];
			Tex t = unitIndex >= 0 && unitIndex < BIND_UNITS ? textures.get(bound[unitIndex]) : null;
			boolean shadow = p.linked.shadowSamplers.get(i);
			if (t != null && (t.mtl == 0L || shadow != (t.format == DEPTH32F) && shadow)) {
				t = null;
			}
			long mtl = t != null ? t.mtl : shadow ? whiteDepth : white;
			long samp = t != null ? shadow ? compareSampler(t) : sampler(t) : shadow ? compareSampler(DEFAULT_TEX) : sampler(DEFAULT_TEX);
			boolean ownSampler = i < MetalGlsl.BOUND_SAMPLERS; // later ones use a constexpr sampler (Metal has 16 slots)
			if (mtl != curProgTex[i] || ownSampler && samp != curProgSamp[i]) {
				objc_msgSend(e, S_FTEX, mtl, i);
				if (ownSampler) {
					objc_msgSend(e, S_FSAMP, samp, i);
				}
				if (p.linked.vertexSamplers) {
					objc_msgSend(e, S_VTEX, mtl, i);
					if (ownSampler) {
						objc_msgSend(e, S_VSAMP, samp, i);
					}
				}
				curProgTex[i] = mtl;
				curProgSamp[i] = samp;
			}
		}
		if (p.units.length > 0) {
			curTex[0] = curTex[1] = curSamp[0] = curSamp[1] = -1L;
		}
	}

	private static void putMatAt(ByteBuffer v, int base, int offset, float[] m) {
		if (offset >= 0) {
			for (int i = 0; i < 16; i++) {
				v.putFloat(base + offset + i * 4, m[i]);
			}
		}
	}

	/** 4x4 inverse (column-major); false if singular. */
	private static boolean invert(float[] m, float[] out) {
		float[] o = out;
		o[0] = m[5] * m[10] * m[15] - m[5] * m[11] * m[14] - m[9] * m[6] * m[15] + m[9] * m[7] * m[14] + m[13] * m[6] * m[11] - m[13] * m[7] * m[10];
		o[4] = -m[4] * m[10] * m[15] + m[4] * m[11] * m[14] + m[8] * m[6] * m[15] - m[8] * m[7] * m[14] - m[12] * m[6] * m[11] + m[12] * m[7] * m[10];
		o[8] = m[4] * m[9] * m[15] - m[4] * m[11] * m[13] - m[8] * m[5] * m[15] + m[8] * m[7] * m[13] + m[12] * m[5] * m[11] - m[12] * m[7] * m[9];
		o[12] = -m[4] * m[9] * m[14] + m[4] * m[10] * m[13] + m[8] * m[5] * m[14] - m[8] * m[6] * m[13] - m[12] * m[5] * m[10] + m[12] * m[6] * m[9];
		o[1] = -m[1] * m[10] * m[15] + m[1] * m[11] * m[14] + m[9] * m[2] * m[15] - m[9] * m[3] * m[14] - m[13] * m[2] * m[11] + m[13] * m[3] * m[10];
		o[5] = m[0] * m[10] * m[15] - m[0] * m[11] * m[14] - m[8] * m[2] * m[15] + m[8] * m[3] * m[14] + m[12] * m[2] * m[11] - m[12] * m[3] * m[10];
		o[9] = -m[0] * m[9] * m[15] + m[0] * m[11] * m[13] + m[8] * m[1] * m[15] - m[8] * m[3] * m[13] - m[12] * m[1] * m[11] + m[12] * m[3] * m[9];
		o[13] = m[0] * m[9] * m[14] - m[0] * m[10] * m[13] - m[8] * m[1] * m[14] + m[8] * m[2] * m[13] + m[12] * m[1] * m[10] - m[12] * m[2] * m[9];
		o[2] = m[1] * m[6] * m[15] - m[1] * m[7] * m[14] - m[5] * m[2] * m[15] + m[5] * m[3] * m[14] + m[13] * m[2] * m[7] - m[13] * m[3] * m[6];
		o[6] = -m[0] * m[6] * m[15] + m[0] * m[7] * m[14] + m[4] * m[2] * m[15] - m[4] * m[3] * m[14] - m[12] * m[2] * m[7] + m[12] * m[3] * m[6];
		o[10] = m[0] * m[5] * m[15] - m[0] * m[7] * m[13] - m[4] * m[1] * m[15] + m[4] * m[3] * m[13] + m[12] * m[1] * m[7] - m[12] * m[3] * m[5];
		o[14] = -m[0] * m[5] * m[14] + m[0] * m[6] * m[13] + m[4] * m[1] * m[14] - m[4] * m[2] * m[13] - m[12] * m[1] * m[6] + m[12] * m[2] * m[5];
		o[3] = -m[1] * m[6] * m[11] + m[1] * m[7] * m[10] + m[5] * m[2] * m[11] - m[5] * m[3] * m[10] - m[9] * m[2] * m[7] + m[9] * m[3] * m[6];
		o[7] = m[0] * m[6] * m[11] - m[0] * m[7] * m[10] - m[4] * m[2] * m[11] + m[4] * m[3] * m[10] + m[8] * m[2] * m[7] - m[8] * m[3] * m[6];
		o[11] = -m[0] * m[5] * m[11] + m[0] * m[7] * m[9] + m[4] * m[1] * m[11] - m[4] * m[3] * m[9] - m[8] * m[1] * m[7] + m[8] * m[3] * m[5];
		o[15] = m[0] * m[5] * m[10] - m[0] * m[6] * m[9] - m[4] * m[1] * m[10] + m[4] * m[2] * m[9] + m[8] * m[1] * m[6] - m[8] * m[2] * m[5];
		float det = m[0] * o[0] + m[1] * o[4] + m[2] * o[8] + m[3] * o[12];
		if (det == 0) {
			return false;
		}
		det = 1 / det;
		for (int i = 0; i < 16; i++) {
			o[i] *= det;
		}
		return true;
	}

	static long drawCalls;
	private static final ByteBuffer progConst = ByteBuffer.allocateDirect(SLOTS * 16).order(ByteOrder.nativeOrder());
	private static final long progConstAddr = Objc.address(progConst);

	/** Current values for attributes without an array: color, texcoords, normal; generic attributes (0, 0, 0, 1). */
	private static void bindConstants(long e, boolean program) {
		ByteBuffer c = program ? progConst : cstB;
		for (int i = 0; i < 4; i++) {
			c.putFloat(16 + i * 4, color[i]);
			c.putFloat(32 + i * 4, i < 2 ? tc0[i] : i == 3 ? 1 : 0);
			c.putFloat(48 + i * 4, i < 2 ? tc1[i] : i == 3 ? 1 : 0);
			c.putFloat(64 + i * 4, i < 3 ? normal[i] : 0);
		}
		if (program) {
			for (int s = 5; s < SLOTS; s++) {
				c.putFloat(s * 16, 0).putFloat(s * 16 + 4, 0).putFloat(s * 16 + 8, 0).putFloat(s * 16 + 12, 1);
			}
			objc_msgSend(e, S_VBYTES, progConstAddr, SLOTS * 16L, 17L);
		} else {
			objc_msgSend(e, S_VBYTES, cst, 80L, 6L);
			put(cstI, 4, color, 4);
			put(cstI, 8, tc0, 2);
			put(cstI, 12, tc1, 2);
			put(cstI, 16, normal, 3);
			cstSent = true;
			dirty &= ~D_CONST;
		}
	}

	private static boolean same(int[] sent, int at, float[] v, int n) {
		for (int i = 0; i < n; i++) {
			if (sent[at + i] != Float.floatToRawIntBits(v[i])) {
				return false;
			}
		}
		return true;
	}

	/** prepare() and the attribute constants, for a draw with the layout in dFmt/dStride. */
	private static boolean prepareDraw(boolean program) {
		if (!prepare(FIXED)) {
			return false;
		}
		if (program) {
			bindConstants(renc, true);
			dirty = 0; // see stream(); without a waiting draw everything is looked at again anyway
		} else if (partDraw && cstSent) {
			return true; // (bound once in any case: absent attributes are in the vertex descriptor)
		} else if ((dirty & D_CONST) != 0 && !(cstSent && (dFmt[COL] != 0 || same(cstI, 4, color, 4)) && (dFmt[TEX0] != 0 || same(cstI, 8, tc0, 2))
				&& (dFmt[TEX1] != 0 || same(cstI, 12, tc1, 2)) && (dFmt[NRM] != 0 || same(cstI, 16, normal, 3)))) {
			chg(); // only values this layout reads count; the mark stays until all are sent
			bindConstants(renc, false);
		}
		return true;
	}

	/** Binds dBuf/dOff where they differ. Returns the first vertex: not 0 when the buffers bound now reach the data. */
	private static long bindVertices(boolean program) {
		long e = renc;
		if (!program) { // (a program could read the vertex number)
			int stride = dStride[POS];
			long d = dOff[POS] - curOff[1 + POS];
			if (dBuf[POS] == curBuf[1 + POS] && d >= 0L && d % stride == 0L) {
				boolean ok = true;
				for (int i = 1; i < 5; i++) {
					ok &= dFmt[i] == 0 || dBuf[i] == curBuf[1 + i] && dStride[i] == stride && dOff[i] - curOff[1 + i] == d;
				}
				if (ok) {
					return d / stride;
				}
			}
		}
		for (int i = 0; i < (program ? SLOTS : 5); i++) {
			if (dFmt[i] != 0 && (dBuf[i] != curBuf[1 + i] || dOff[i] != curOff[1 + i])) {
				objc_msgSend(e, S_VBUF, dBuf[i], dOff[i], 1L + i);
				curBuf[1 + i] = dBuf[i];
				curOff[1 + i] = dOff[i];
			}
		}
		return 0L;
	}

	private static void draw(int mode, int count) {
		flushBatch();
		boolean program = Programs.current != null;
		if (!prepareDraw(program)) {
			return;
		}
		if (TR != null) trDraw(mode, count); // lunar-trace
		emit(mode, count, bindVertices(program));
	}

	/** The Metal draw call for vertices [base, base+count) of the buffers bound. */
	private static void emit(int mode, int count, long base) {
		long e = renc;
		drawCalls++;
		switch (mode) {
			case 7: // GL_QUADS
				count &= ~3;
				if (count > 0) {
					drawIndexed(e, count / 4 * 6L, indexBuffer(true, count), base);
				}
				break;
			case 6: case 9: // GL_TRIANGLE_FAN, GL_POLYGON
				if (count >= 3) {
					drawIndexed(e, (count - 2) * 3L, indexBuffer(false, count), base);
				}
				break;
			default:
				long prim = mode == 0 ? 0 : mode == 1 ? 1 : mode == 2 || mode == 3 ? 2 : mode == 4 ? 3 : 4;
				objc_msgSend(e, S_DRAW, prim, base, (long)count);
		}
	}

	private static void drawIndexed(long e, long indices, long idx, long base) {
		if (base == 0L) {
			objc_msgSend(e, S_DRAW_IDX, 3L, indices, 1L, idx, 0L);
		} else {
			objc_msgSend(e, S_DRAW_IDX_INST, 3L, indices, 1L, idx, 0L, 1L, base, 0L);
		}
	}

	private static final long S_DRAW_IDX_INST = sel("drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferOffset:instanceCount:baseVertex:baseInstance:");

	/** Terrain: per chunk only a buffer bind and a draw; its camera-relative offset is read via base_instance. */
	static void drawTerrain(long[] bufs, int[] counts, float[] offs, int n, int stride) {
		flushBatch();
		terrainStride = stride;
		if (n == 0 || !prepare(TERRAIN)) {
			return;
		}
		long e = renc;
		boolean program = Programs.current != null;
		alloc(n * 16L);
		int max = 0;
		for (int i = 0; i < n; i++) {
			max = Math.max(max, counts[i]);
		}
		if (ChunkArena.MODE == ChunkArena.JAVA) { // else drawChunks copies them
			for (int i = 0; i < n * 4; i++) {
				rView.putFloat((int)rOff + i * 4, offs[i]);
			}
		}
		objc_msgSend(e, S_VBUF, rBuf, rOff, program ? 29L : 2L);
		if (program) {
			bindConstants(e, true);
		}
		long idx = indexBuffer(true, max);
		if (ChunkArena.MODE != ChunkArena.JAVA) { // lunar-terrain: the loop below in one native call
			Objc.drawChunks(e, bufs, counts, offs, n, rAddr + rOff, ChunkArena.buffers, idx, stride, program);
			drawCalls += n;
			curBuf[1] = curBuf[2] = curBuf[29] = -1L;
			return;
		}
		for (int i = 0; i < n; i++) {
			objc_msgSend(e, S_VBUF, bufs[i], 0L, 1L);
			objc_msgSend(e, S_DRAW_IDX_INST, 3L, counts[i] / 4 * 6L, 1L, idx, 0L, 1L, 0L, (long)i);
			drawCalls++;
		}
		curBuf[1] = curBuf[2] = curBuf[29] = -1L;
	}

	/** Vertex memory of one chunk layer: an MTLBuffer, or a ChunkArena block (negative). */
	static long newBuffer(ByteBuffer data, long len) {
		if (ChunkArena.MODE == ChunkArena.ARENA) {
			long block = ChunkArena.store(device, address(data), len);
			if (block != 0L) {
				return block;
			}
		}
		return objc_msgSend(device, sel("newBufferWithBytes:length:options:"), address(data), len, 0L);
	}

	/** Width or height of a texture, 0 if unknown (render thread). */
	public static int textureSize(int id, boolean height) {
		Tex t = textures.get(id);
		return t == null ? 0 : height ? t.h : t.w;
	}

	private static final long S_NEW_BUFFER = sel("newBufferWithBytes:length:options:");

	/** newBuffer from any thread (chunk workers): creating Metal buffers is thread-safe. */
	static long newBufferAnyThread(ByteBuffer data, long len) {
		long pool = Objc.objc_autoreleasePoolPush();
		try {
			if (ChunkArena.MODE == ChunkArena.ARENA) {
				long block = ChunkArena.store(device, address(data), len);
				if (block != 0L) {
					return block;
				}
			}
			return objc_msgSend(device, S_NEW_BUFFER, address(data), len, 0L);
		} finally {
			Objc.objc_autoreleasePoolPop(pool);
		}
	}

		static void releaseBuffer(long buf) {
		if (buf < 0L) {
			ChunkArena.release(buf, frame);
		} else if (buf != 0L) {
			send(buf, "release"); // command buffers retain what they use
		}
	}

	private static final Tex DEFAULT_TEX = new Tex();

	// Immediate mode: pos float3, color ubyte4, uv0 float2, uv1 float2, normal byte4 (36 bytes).
	private static ByteBuffer imm = ByteBuffer.allocateDirect(36 * 4096).order(ByteOrder.nativeOrder());
	private static int immMode = -1, immCount;

	private static void vertex(float x, float y, float z) {
		if (imm.remaining() < 36) {
			ByteBuffer n = ByteBuffer.allocateDirect(imm.capacity() * 2).order(ByteOrder.nativeOrder());
			imm.flip();
			n.put(imm);
			imm = n;
		}
		imm.putFloat(x).putFloat(y).putFloat(z);
		for (int i = 0; i < 4; i++) {
			imm.put((byte)Math.round(Math.max(0, Math.min(1, color[i])) * 255));
		}
		imm.putFloat(tc0[0]).putFloat(tc0[1]).putFloat(tc1[0]).putFloat(tc1[1]);
		imm.put((byte)(normal[0] * 127)).put((byte)(normal[1] * 127)).put((byte)(normal[2] * 127)).put((byte)0);
		immCount++;
	}

	// ---------------------------------------------------------------- misc

	private static final Set<String> warned = new HashSet<String>();

	private static void warnOnce(String what) {
		if (warned.add(what)) {
			LOG.warn("Graft: unsupported {}", what);
		}
	}

	private static final float[] scratch4 = new float[4];

	/** The four values of a glLight/glFog/... call: an array of their own only while a display list keeps them. */
	private static float[] params4(FloatBuffer b) {
		int p = b.position();
		if (rec != null || b.limit() - p < 4) {
			return floats(b, rec != null ? new float[4] : scratch4);
		}
		float[] v = scratch4;
		v[0] = b.get(p);
		v[1] = b.get(p + 1);
		v[2] = b.get(p + 2);
		v[3] = b.get(p + 3);
		return v;
	}

	private static float[] floats(FloatBuffer b, int n) {
		return floats(b, new float[n]);
	}

	private static float[] floats(FloatBuffer b, float[] v) {
		int n = v.length;
		java.util.Arrays.fill(v, 0f);
		for (int i = 0; i < n && b.position() + i < b.limit(); i++) {
			v[i] = b.get(b.position() + i);
		}
		return v;
	}

	// ================================================================ GL11

	public static void glEnable(int cap) {
		if (MGL.TR != null) MGL.tr("glEnable", cap); // lunar-trace
		setCap(cap, true);
	}

	public static void glDisable(int cap) {
		if (MGL.TR != null) MGL.tr("glDisable", cap); // lunar-trace
		setCap(cap, false);
	}

	private static void setCap(final int cap, final boolean on) {
		if (rec != null && record(new Op() {
			public void run() {
				setCap(cap, on);
			}
		})) {
			return;
		}
		switch (cap) {
			case 0xBE2: st.blend = on; dirty |= D_PIPE; break;
			case 0xBC0: st.alphaTest = on; dirty |= D_FS; break;
			case 0xB71: st.depthTest = on; dirty |= D_DYN; break;
			case 0xB44: st.cull = on; dirty |= D_DYN; break;
			case 0xB60: st.fog = on; dirty |= D_FS; break;
			case 0xB50: st.lighting = on; dirty |= D_VS; break;
			case 0x4000: st.light0 = on; dirty |= D_VS; break;
			case 0x4001: st.light1 = on; dirty |= D_VS; break;
			case 0x8037: st.polyOffset = on; dirty |= D_DYN; break;
			case 0xC11: st.scissorTest = on; dirty |= D_DYN; break;
			case 0xDE1:
				st.tex2d[fx()] = on;
				dirty |= D_TEX;
				if (unit == 0 && dev.graft.legacy.shaders.ShaderPipeline.active) {
					dev.graft.legacy.shaders.ShaderPipeline.textureToggled(on);
				}
				break;
			default: // normalize, rescale normal, color material, texgen, logic op, line smooth: no effect here
				st.setOther(cap, on); // lunar-compat: remembered for glIsEnabled only
		}
	}

	/**
	 * lunar-compat: GL11.glIsEnabled, answered from the flags glEnable/glDisable (setCap) write, in the current State (so
	 * glPushAttrib/glPopAttrib and display lists that toggle capabilities are reflected once they have run). GL_TEXTURE_2D
	 * is per texture unit: the active unit's flag (st.tex2d[fx()], the slot setCap writes). Capabilities MGL does not act
	 * on answer what was last set (State.otherCaps); texgen is kept globally there, not per unit.
	 */
	public static boolean glIsEnabled(int cap) {
		if (MGL.TR != null) MGL.tr("glIsEnabled", cap); // lunar-trace
		switch (cap) {
			case 0xBE2: return st.blend;
			case 0xBC0: return st.alphaTest;
			case 0xB71: return st.depthTest;
			case 0xB44: return st.cull;
			case 0xB60: return st.fog;
			case 0xB50: return st.lighting;
			case 0x4000: return st.light0;
			case 0x4001: return st.light1;
			case 0x8037: return st.polyOffset;
			case 0xC11: return st.scissorTest;
			case 0xDE1: return st.tex2d[fx()];
			default: return st.other(cap);
		}
	}

	public static void glAlphaFunc(final int func, final float ref) {
		if (MGL.TR != null) MGL.tr("glAlphaFunc", func, ref); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glAlphaFunc(func, ref);
			}
		})) {
			return;
		}
		st.alphaFunc = func;
		st.alphaRef = ref;
		dirty |= D_FS;
	}

	public static void glBlendFunc(int s, int d) {
		if (MGL.TR != null) MGL.tr("glBlendFunc", s, d); // lunar-trace
		glBlendFuncSeparate(s, d, s, d);
	}

	public static void glBlendFuncSeparate(final int sRgb, final int dRgb, final int sA, final int dA) {
		if (MGL.TR != null) MGL.tr("glBlendFuncSeparate", sRgb, dRgb, sA, dA); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glBlendFuncSeparate(sRgb, dRgb, sA, dA);
			}
		})) {
			return;
		}
		st.srcRgb = sRgb;
		st.dstRgb = dRgb;
		st.srcA = sA;
		st.dstA = dA;
		dirty |= D_PIPE;
	}

	public static void glBlendFuncSeparateEXT(int sRgb, int dRgb, int sA, int dA) {
		if (MGL.TR != null) MGL.tr("glBlendFuncSeparateEXT", sRgb, dRgb, sA, dA); // lunar-trace
		glBlendFuncSeparate(sRgb, dRgb, sA, dA);
	}

	public static void glBlendEquation(final int mode) {
		if (MGL.TR != null) MGL.tr("glBlendEquation", mode); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glBlendEquation(mode);
			}
		})) {
			return;
		}
		st.blendEq = mode;
		dirty |= D_PIPE;
	}

	public static void glDepthFunc(final int func) {
		if (MGL.TR != null) MGL.tr("glDepthFunc", func); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glDepthFunc(func);
			}
		})) {
			return;
		}
		st.depthFunc = func;
		dirty |= D_DYN;
	}

	public static void glDepthMask(final boolean flag) {
		if (MGL.TR != null) MGL.tr("glDepthMask", flag); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glDepthMask(flag);
			}
		})) {
			return;
		}
		st.depthMask = flag;
		dirty |= D_DYN;
	}

	public static void glColorMask(final boolean r, final boolean g, final boolean b, final boolean a) {
		if (MGL.TR != null) MGL.tr("glColorMask", r, g, b, a); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glColorMask(r, g, b, a);
			}
		})) {
			return;
		}
		st.colorMask = (r ? 1 : 0) | (g ? 2 : 0) | (b ? 4 : 0) | (a ? 8 : 0);
		dirty |= D_PIPE;
	}

	public static void glCullFace(final int mode) {
		if (MGL.TR != null) MGL.tr("glCullFace", mode); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glCullFace(mode);
			}
		})) {
			return;
		}
		st.cullFace = mode;
		dirty |= D_DYN;
	}

	public static void glPolygonOffset(final float factor, final float units) {
		if (MGL.TR != null) MGL.tr("glPolygonOffset", factor, units); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glPolygonOffset(factor, units);
			}
		})) {
			return;
		}
		st.polyFactor = factor;
		st.polyUnits = units;
		dirty |= D_DYN;
	}

	// lunar-compat: remembered only so glGetInteger(GL_SHADE_MODEL) returns what was last set (GL_SMOOTH at start, as in
	// GL). MGL always interpolates colors; this has no rendering effect and is not part of glPushAttrib or display lists.
	private static int shadeModel = 0x1D01;

	public static void glShadeModel(int mode) {
		if (MGL.TR != null) MGL.tr("glShadeModel", mode); // lunar-trace
		shadeModel = mode; // lunar-compat
	}

	public static void glLineWidth(float width) {
		if (MGL.TR != null) MGL.tr("glLineWidth", width); // lunar-trace
	}

	/** Lunar's emote renderer draws the bones as points while F3 is open; without a size they covered up to 511 x 511 pixels. */
	public static void glPointSize(final float size) {
		if (MGL.TR != null) MGL.tr("glPointSize", size); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glPointSize(size);
			}
		})) {
			return;
		}
		if (size > 0f) { // else GL_INVALID_VALUE: no change
			st.pointSize = size;
			dirty |= D_VS;
		}
	}

	public static void glLogicOp(int op) {
		if (MGL.TR != null) MGL.tr("glLogicOp", op); // lunar-trace
	}

	public static void glColorMaterial(int face, int mode) {
		if (MGL.TR != null) MGL.tr("glColorMaterial", face, mode); // lunar-trace
	}

	public static void glTexGeni(int coord, int pname, int param) {
		if (MGL.TR != null) MGL.tr("glTexGeni", coord, pname, param); // lunar-trace
	}

	public static void glTexGen(int coord, int pname, FloatBuffer params) {
		if (MGL.TR != null) MGL.tr("glTexGen", coord, pname, params); // lunar-trace
	}

	public static void glClearColor(float r, float g, float b, float a) {
		if (MGL.TR != null) MGL.tr("glClearColor", r, g, b, a); // lunar-trace
		clearR = r;
		clearG = g;
		clearB = b;
		clearA = a;
	}

	public static void glClearDepth(double depth) {
		if (MGL.TR != null) MGL.tr("glClearDepth", depth); // lunar-trace
		clearDepth = depth;
	}

	private static float[][] clearColors;

	/** One render pass that clears the draw buffers to their own colors (null entry = glClearColor) and depth if asked. */
	public static void clearBuffers(float[][] colors, boolean depth) {
		clearColors = colors;
		glClear(depth ? 0x4100 : 0x4000);
		clearColors = null;
	}

	public static void glClear(int mask) {
		if (MGL.TR != null) MGL.tr("glClear", mask); // lunar-trace
		flushBatch();
		boolean c = (mask & 0x4000) != 0, d = (mask & 0x100) != 0;
		if (!c && !d) {
			return;
		}
		if (!MERGE_CLEARS || clearColors != null) {
			beginPass(c, d);
			return;
		}
		boolean open = renc != 0L && encFb == drawFb;
		if (open && !c && (!encDepth || clearDepthInPass())) {
			return; // no depth buffer: nothing to clear
		}
		holdClear(c, d);
	}

	public static void glViewport(int x, int y, int w, int h) {
		if (MGL.TR != null) MGL.tr("glViewport", x, y, w, h); // lunar-trace
		dirty |= D_DYN;
		vx = x;
		vy = y;
		vw = w;
		vh = h;
	}

	public static void glScissor(int x, int y, int w, int h) {
		if (MGL.TR != null) MGL.tr("glScissor", x, y, w, h); // lunar-trace
		dirty |= D_DYN;
		sx = x;
		sy = y;
		sw = w;
		sh = h;
	}

	public static void glPushAttrib(int mask) {
		if (MGL.TR != null) MGL.tr("glPushAttrib", mask); // lunar-trace
		attribStack.add(st.copyTo(attribFree.isEmpty() ? new State() : attribFree.remove(attribFree.size() - 1)));
	}

	public static void glPopAttrib() {
		if (MGL.TR != null) MGL.tr("glPopAttrib"); // lunar-trace
		if (!attribStack.isEmpty()) {
			attribFree.add(st);
			st = attribStack.remove(attribStack.size() - 1);
			dirty = D_ALL;
		}
	}

	/** Reported to Minecraft, Forge and OptiFine in place of a GL context's strings. */
	public static String glGetString(int name) {
		if (MGL.TR != null) MGL.tr("glGetString", name); // lunar-trace
		switch (name) {
			case 0x1F00: return "Apple";
			case 0x1F01: return string(send(device, "name")) + " (Graft)";
			case 0x1F02: return "2.1 Graft";
			default: return "";
		}
	}

	private static org.lwjgl.opengl.ContextCapabilities caps;

	/**
	 * GLContext.getCapabilities(): a ContextCapabilities built without a context, advertising what MGL implements:
	 * GL 2.0 (OptiFine's shader packs, translated by MetalGlsl) and ARB/EXT framebuffer objects. GL 2.1 and the ARB
	 * shader extensions stay off, which keeps vanilla's post-processing shaders (Super Secret Settings) disabled.
	 */
	public static org.lwjgl.opengl.ContextCapabilities getCapabilities() {
		if (caps == null) {
			try {
				java.lang.reflect.Field u = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
				u.setAccessible(true);
				caps = (org.lwjgl.opengl.ContextCapabilities)((sun.misc.Unsafe)u.get(null)).allocateInstance(org.lwjgl.opengl.ContextCapabilities.class);
				for (String f : new String[] {"OpenGL11", "OpenGL12", "OpenGL13", "OpenGL14", "OpenGL15", "OpenGL20", "GL_ARB_multitexture",
					"GL_ARB_vertex_buffer_object", "GL_ARB_framebuffer_object", "GL_EXT_framebuffer_object", "GL_EXT_blend_func_separate",
					"GL_ARB_texture_non_power_of_two", "GL_EXT_blend_subtract", "GL_EXT_blend_minmax", "GL_ARB_depth_texture"}) {
					java.lang.reflect.Field field = org.lwjgl.opengl.ContextCapabilities.class.getField(f);
					field.setAccessible(true);
					field.setBoolean(caps, true);
				}
			} catch (Exception e) {
				throw new IllegalStateException("Graft: could not build GL capabilities", e);
			}
		}
		return caps;
	}

	/** Every LWJGL GL call MGL does not implement is replaced by a default value and this (see GlTransformer). */
	public static void unsupported(String call) {
		warnOnce(call);
	}

	public static void glFlush() {
		if (MGL.TR != null) MGL.tr("glFlush"); // lunar-trace
	}

	public static void glFinish() {
		if (MGL.TR != null) MGL.tr("glFinish"); // lunar-trace
	}

	public static void glHint(int target, int mode) {
		if (MGL.TR != null) MGL.tr("glHint", target, mode); // lunar-trace
	}

	public static void glDrawBuffer(int mode) {
		if (MGL.TR != null) MGL.tr("glDrawBuffer", mode); // lunar-trace
	}

	public static void glColor3f(float r, float g, float b) {
		if (MGL.TR != null) MGL.tr("glColor3f", r, g, b); // lunar-trace
		glColor4f(r, g, b, 1);
	}

	public static void glGenTextures(IntBuffer out) {
		if (MGL.TR != null) MGL.tr("glGenTextures", out); // lunar-trace
		for (int i = out.position(); i < out.limit(); i++) {
			out.put(i, glGenTextures());
		}
	}

	public static float glGetFloat(int pname) {
		if (MGL.TR != null) MGL.tr("glGetFloat", pname); // lunar-trace
		// lunar-compat: scalar state MGL tracks; GL_CURRENT_COLOR's first component, as LWJGL's single-value getter returns.
		float v = pname == 0xB00 ? color[0] : floatParam(pname);
		if (!Float.isNaN(v)) {
			return v;
		}
		unsupported("glGetFloat 0x" + Integer.toHexString(pname));
		return 0;
	}

	/** lunar-compat: single-valued float state for glGetFloat, from the fields the setters write; NaN = not tracked. */
	private static float floatParam(int pname) {
		switch (pname) {
			case 0xBC2: return st.alphaRef; // GL_ALPHA_TEST_REF (glAlphaFunc)
			case 0xB62: return st.fogDensity; // GL_FOG_DENSITY
			case 0xB63: return st.fogStart; // GL_FOG_START
			case 0xB64: return st.fogEnd; // GL_FOG_END
			case 0xB11: return st.pointSize; // GL_POINT_SIZE
			case 0x8038: return st.polyFactor; // GL_POLYGON_OFFSET_FACTOR
			case 0x2A00: return st.polyUnits; // GL_POLYGON_OFFSET_UNITS
			case 0xB73: return (float)clearDepth; // GL_DEPTH_CLEAR_VALUE
			default: return Float.NaN;
		}
	}

	public static void glTexSubImage2D(int target, int level, int x, int y, int width, int height, int format, int type, ByteBuffer pixels) {
		if (MGL.TR != null) MGL.tr("glTexSubImage2D", target, level, x, y, width, height, format, type, pixels); // lunar-trace
		flushBatch();
		texSubImage(level, x, y, width, height, format, type, pixels);
	}

	public static void glGenerateMipmapEXT(int target) {
		if (MGL.TR != null) MGL.tr("glGenerateMipmapEXT", target); // lunar-trace
		glGenerateMipmap(target);
	}

	// ---- render scale (MetalFX)

	private static final int SCALED_FB = -100, SCALED_COLOR = -101, SCALED_DEPTH = -102;
	private static int scaledFor = -1, mainRead;
	private static float scaledFactor = 1f;
	private static final boolean SCALE_DIRECT = !"false".equals(System.getProperty("graft.scaleDirect"));
	private static long scaler, scalerOut;
	private static final int[] scalerKey = new int[4];
	private static Boolean metalFx;

	static boolean metalFxAvailable() {
		if (metalFx == null) {
			long c = Objc.objc_getClass("MTLFXSpatialScalerDescriptor");
			metalFx = c != 0L && objc_msgSend(c, sel("supportsDevice:"), device) != 0L;
			LOG.info("Graft: MetalFX upscaling {}", metalFx ? "available" : "unavailable");
		}
		return metalFx;
	}

	/** Starts drawing the world into a w x h stand-in for framebuffer `main` (0 = the window). */
	static boolean beginScaled(int main, int w, int h) {
		flushBatch();
		dirty = D_ALL;
		flushClears();
		Tex c = tex(SCALED_COLOR);
		if (c.mtl == 0L || c.w != w || c.h != h) {
			if (c.mtl != 0L) {
				send(c.mtl, "release");
			}
			c.mtl = newTexture(w, h, 1, BGRA8);
			c.w = w;
			c.h = h;
			c.levels = 1;
			Long d = renderbuffers.remove(SCALED_DEPTH);
			if (d != null) {
				send(d, "release");
			}
			renderbuffers.put(SCALED_DEPTH, newTexture(w, h, 1, DEPTH32F));
		}
		Fbo f = fbos.get(SCALED_FB);
		if (f == null) {
			fbos.put(SCALED_FB, f = new Fbo());
		}
		f.color[0] = SCALED_COLOR;
		f.depth = SCALED_DEPTH;
		int fullW = main == 0 ? defW : fboWidth(main);
		scaledFactor = fullW > 0 ? (float)w / fullW : 1f;
		scaledFor = main;
		mainRead = readFb;
		if (drawFb == main) {
			drawFb = SCALED_FB;
		}
		if (readFb == main) {
			readFb = SCALED_FB;
		}
		if (encFb == main) {
			endEncoders();
		}
		return true;
	}

	private static int fboWidth(int fb) {
		Fbo f = fbos.get(fb);
		Tex t = f == null ? null : textures.get(f.color[0]);
		return t == null ? 0 : t.w;
	}

	/** Upscales the scaled world into the real framebuffer with the MetalFX spatial scaler and restores bindings. */
	static void endScaled() {
		flushBatch();
		flushWindow();
		int main = scaledFor;
		scaledFor = -1;
		if (drawFb == SCALED_FB) {
			drawFb = main;
		}
		if (readFb == SCALED_FB) {
			readFb = main;
		}
		endEncoders();
		Tex src = textures.get(SCALED_COLOR);
		long dst = main == 0 ? fbColor(0) : 0L; // with a held clear applied
		endEncoders();
		int dw = defW, dh = defH, format = BGRA8;
		if (main != 0) {
			Fbo f = fbos.get(main);
			Tex t = f == null ? null : textures.get(f.color[0]);
			if (t == null || t.mtl == 0L) {
				return;
			}
			own(t, true); // lunar-lend: the scaler writes all of it
			dst = t.mtl;
			format = t.format;
			dw = t.w;
			dh = t.h;
		}
		if (src == null || src.mtl == 0L || dst == 0L) {
			return;
		}
		if (scaler == 0L || scalerKey[0] != src.w || scalerKey[1] != src.h || scalerKey[2] != dw || scalerKey[3] != dh) {
			releaseObject(scaler);
			releaseObject(scalerOut);
			scalerOut = 0L;
			long desc = send(send(cls("MTLFXSpatialScalerDescriptor"), "alloc"), "init");
			send(desc, "setInputWidth:", src.w);
			send(desc, "setInputHeight:", src.h);
			send(desc, "setOutputWidth:", dw);
			send(desc, "setOutputHeight:", dh);
			send(desc, "setColorTextureFormat:", BGRA8);
			send(desc, "setOutputTextureFormat:", BGRA8);
			send(desc, "setColorProcessingMode:", 0L); // perceptual (display-referred 8-bit color)
			scaler = send(desc, "newSpatialScalerWithDevice:", device);
			send(desc, "release");
			if (scaler == 0L) {
				return;
			}
			scalerKey[0] = src.w;
			scalerKey[1] = src.h;
			scalerKey[2] = dw;
			scalerKey[3] = dh;
		}
		// lunar-scale: the scaler draws into the target itself when it asks for no more than newTexture gives it (render target
		// and shader read, as on Apple GPUs). Otherwise, as before, into a texture of its own that a blit copies: that copy
		// cost 0.17 ms and more at 3600x2200.
		boolean direct = SCALE_DIRECT && format == BGRA8 && (send(scaler, "outputTextureUsage") & ~5L) == 0L;
		if (!direct && scalerOut == 0L) {
			long d = objc_msgSend(cls("MTLTextureDescriptor"), sel("texture2DDescriptorWithPixelFormat:width:height:mipmapped:"), BGRA8, dw, dh, 0L);
			send(d, "setUsage:", send(scaler, "outputTextureUsage") | 1L);
			send(d, "setStorageMode:", 2L);
			scalerOut = send(device, "newTextureWithDescriptor:", d);
		}
		send(scaler, "setColorTexture:", src.mtl);
		send(scaler, "setOutputTexture:", direct ? dst : scalerOut);
		send(scaler, "setInputContentWidth:", src.w);
		send(scaler, "setInputContentHeight:", src.h);
		send(scaler, "encodeToCommandBuffer:", cmd());
		if (!direct) {
			Objc.texToTex(blit(), scalerOut, 0, 0, dw, dh, dst, 0, 0, 0);
			endEncoders();
		}
		if (PARK && partN[frame] < 4) { // lunar-park: the world on its way now, the pass after it alone in its command buffer
			commitPart(cmd);
			cmd = 0L;
		}
	}

	/** glDrawBuffers: which color attachment each fragment output writes (per framebuffer, as in GL). */
	public static void glDrawBuffers(IntBuffer buffers) {
		if (MGL.TR != null) MGL.tr("glDrawBuffers", buffers); // lunar-trace
		int n = buffers.remaining();
		int[] draw = new int[Math.min(n, 8)];
		for (int i = 0; i < draw.length; i++) {
			int b = buffers.get(buffers.position() + i);
			draw[i] = b >= 0x8CE0 && b < 0x8CF0 ? b - 0x8CE0 : -1;
		}
		setDrawBuffers(draw);
	}

	public static void glDrawBuffers(int buffer) {
		if (MGL.TR != null) MGL.tr("glDrawBuffers", buffer); // lunar-trace
		setDrawBuffers(new int[] {buffer >= 0x8CE0 && buffer < 0x8CF0 ? buffer - 0x8CE0 : -1});
	}

	private static void setDrawBuffers(int[] draw) {
		Fbo f = fbos.get(drawFb);
		if (f == null || java.util.Arrays.equals(f.draw, draw)) {
			return;
		}
		flushBatch();
		flushClears();
		f.draw = draw;
		if (encFb == drawFb) {
			endEncoders();
		}
	}

	public static void glReadBuffer(int mode) {
		if (MGL.TR != null) MGL.tr("glReadBuffer", mode); // lunar-trace
		Fbo f = fbos.get(readFb);
		if (f != null && mode >= 0x8CE0 && mode < 0x8CF0) {
			f.read = mode - 0x8CE0;
		}
	}

	// ---- generic vertex attributes (shader programs)

	public static void glVertexAttribPointer(int index, int size, int type, boolean normalized, int stride, ByteBuffer buffer) {
		if (MGL.TR != null) MGL.tr("glVertexAttribPointer", index, size, type, normalized, stride, buffer); // lunar-trace
		if (index >= 5 && index < SLOTS) {
			arrNorm[index] = normalized;
			setPointer(index, size, type, stride, address(buffer), 0);
		}
	}

	public static void glVertexAttribPointer(int index, int size, int type, boolean normalized, int stride, long offset) {
		if (MGL.TR != null) MGL.tr("glVertexAttribPointer", index, size, type, normalized, stride, offset); // lunar-trace
		if (index >= 5 && index < SLOTS) {
			arrNorm[index] = normalized;
			setPointer(index, size, type, stride, offset, arrayBuffer);
		}
	}

	public static void glEnableVertexAttribArray(int index) {
		if (MGL.TR != null) MGL.tr("glEnableVertexAttribArray", index); // lunar-trace
		if (index >= 5 && index < SLOTS) {
			arrOn[index] = true;
		}
	}

	public static void glDisableVertexAttribArray(int index) {
		if (MGL.TR != null) MGL.tr("glDisableVertexAttribArray", index); // lunar-trace
		if (index >= 5 && index < SLOTS) {
			arrOn[index] = false;
		}
	}

	private static long depthRead;

	/** glReadPixels of GL_DEPTH_COMPONENT floats (OptiFine's centerDepth): returns last frame's value, no stall. */
	public static void glReadPixels(int x, int y, int width, int height, int format, int type, FloatBuffer pixels) {
		if (MGL.TR != null) MGL.tr("glReadPixels", x, y, width, height, format, type, pixels); // lunar-trace
		if (format != 0x1902 || width != 1 || height != 1) {
			unsupported("glReadPixels float 0x" + Integer.toHexString(format));
			return;
		}
		flushBatch();
		if (depthRead == 0L) {
			depthRead = objc_msgSend(device, sel("newBufferWithLength:options:"), 4L, 0L);
			Objc.view(send(depthRead, "contents"), 4).putFloat(0, 1f);
		}
		pixels.put(pixels.position(), Objc.view(send(depthRead, "contents"), 4).getFloat(0));
		long depth = fbDepth(readFb);
		if (depth != 0L && x >= 0 && y >= 0 && x < (int)send(depth, "width") && y < (int)send(depth, "height")) {
			Objc.texToBuf(blit(), depth, 0, x, y, 1, 1, depthRead, 0, 4, 4);
		}
	}

	public static void glGenerateMipmap(int target) {
		if (MGL.TR != null) MGL.tr("glGenerateMipmap", target); // lunar-trace
		Tex t = textures.get(bound[unit]);
		if (t != null && t.mtl != 0L && t.levels > 1) {
			flushBatch();
			send(blit(), "generateMipmapsForTexture:", t.mtl);
		}
	}

	public static int glGetError() {
		if (MGL.TR != null) MGL.tr("glGetError"); // lunar-trace
		return 0;
	}

	public static int glGetInteger(int pname) {
		if (MGL.TR != null) MGL.tr("glGetInteger", pname); // lunar-trace
		switch (pname) {
			case 0xD33: return 16384; // GL_MAX_TEXTURE_SIZE
			case 0x8069: return bound[unit]; // GL_TEXTURE_BINDING_2D
			case 0x84E2: return 2; // GL_MAX_TEXTURE_UNITS
			case 0x8872: case 0x8B4C: case 0x8869: return 16; // texture image units, vertex texture units, vertex attribs
			case 0x8B49: case 0x8B4A: return 4096; // fragment / vertex uniform components
			case 0x88FF: return 2048; // GL_MAX_ARRAY_TEXTURE_LAYERS
			case 0x8CDF: case 0x8824: return 8; // GL_MAX_COLOR_ATTACHMENTS, GL_MAX_DRAW_BUFFERS
			case 0x84E0: return 0x84C0 + unit; // GL_ACTIVE_TEXTURE
			case 0x8CA6: return drawFb; // GL_DRAW_FRAMEBUFFER_BINDING
			case 0x8CAA: return readFb; // GL_READ_FRAMEBUFFER_BINDING
			case 0x8B8D: return Programs.current != null ? Programs.current.id : 0; // GL_CURRENT_PROGRAM
			// lunar-compat: state that save/restore code reads back, each from the field its setter writes.
			case 0xBC1: return st.alphaFunc; // GL_ALPHA_TEST_FUNC (glAlphaFunc)
			case 0x821B: return 2; // GL_MAJOR_VERSION, matching glGetString(GL_VERSION) "2.1 Graft"
			case 0x821C: return 1; // GL_MINOR_VERSION
			case 0x8894: return arrayBuffer; // GL_ARRAY_BUFFER_BINDING (glBindBuffer)
			case 0x8895: return elementBuffer; // GL_ELEMENT_ARRAY_BUFFER_BINDING (glBindBuffer)
			case 0x85B5: return 0; // GL_VERTEX_ARRAY_BINDING: vertex array objects are not modelled
			case 0xBE1: case 0x80C9: return st.srcRgb; // GL_BLEND_SRC, GL_BLEND_SRC_RGB (glBlendFunc[Separate])
			case 0xBE0: case 0x80C8: return st.dstRgb; // GL_BLEND_DST, GL_BLEND_DST_RGB
			case 0x80CB: return st.srcA; // GL_BLEND_SRC_ALPHA
			case 0x80CA: return st.dstA; // GL_BLEND_DST_ALPHA
			case 0x8009: case 0x883D: return st.blendEq; // GL_BLEND_EQUATION[_RGB], _ALPHA (one equation for both here)
			case 0xB74: return st.depthFunc; // GL_DEPTH_FUNC
			case 0xB72: return st.depthMask ? 1 : 0; // GL_DEPTH_WRITEMASK
			case 0xB45: return st.cullFace; // GL_CULL_FACE_MODE
			case 0xBA0: return matrixMode; // GL_MATRIX_MODE
			case 0xB54: return shadeModel; // GL_SHADE_MODEL (bookkeeping only, see glShadeModel)
			case 0x84E1: return 0x84C0 + clientUnit; // GL_CLIENT_ACTIVE_TEXTURE
			case 0x8CA7: return boundRb; // GL_RENDERBUFFER_BINDING
			case 0xCF5: return unpackAlignment; // GL_UNPACK_ALIGNMENT (glPixelStorei)
			case 0xCF2: return unpackRowLength; // GL_UNPACK_ROW_LENGTH
			case 0xCF4: return unpackSkipPixels; // GL_UNPACK_SKIP_PIXELS
			case 0xCF3: return unpackSkipRows; // GL_UNPACK_SKIP_ROWS
			case 0xD05: return packAlignment; // GL_PACK_ALIGNMENT
			default:
				unsupported("glGetInteger 0x" + Integer.toHexString(pname));
				return 0;
		}
	}

	public static void glGetInteger(int pname, IntBuffer out) {
		if (MGL.TR != null) MGL.tr("glGetInteger", pname, out); // lunar-trace
		if (pname == 0xBA2) { // GL_VIEWPORT
			int p = out.position();
			out.put(p, vx).put(p + 1, vy).put(p + 2, vw).put(p + 3, vh);
			return;
		}
		if (pname == 0xC10) { // lunar-compat: GL_SCISSOR_BOX (glScissor)
			int p = out.position();
			out.put(p, sx).put(p + 1, sy).put(p + 2, sw).put(p + 3, sh);
			return;
		}
		out.put(out.position(), glGetInteger(pname));
	}

	public static void glGetFloat(int pname, FloatBuffer out) {
		if (MGL.TR != null) MGL.tr("glGetFloat", pname, out); // lunar-trace
		float[] m;
		switch (pname) {
			case 0xBA6: m = mvStack[mvTop]; break;
			case 0xBA7: m = prStack[prTop]; break;
			case 0xBA8: m = texStack[fx()][texTop[fx()]]; break;
			case 0xC22: // GL_COLOR_CLEAR_VALUE
				out.put(out.position(), (float)clearR).put(out.position() + 1, (float)clearG).put(out.position() + 2, (float)clearB)
					.put(out.position() + 3, (float)clearA);
				return;
			case 0xB00: // lunar-compat: GL_CURRENT_COLOR, the value glColor4f keeps for vertices without a color array
				out.put(out.position(), color[0]).put(out.position() + 1, color[1]).put(out.position() + 2, color[2])
					.put(out.position() + 3, color[3]);
				return;
			case 0xB66: // lunar-compat: GL_FOG_COLOR (glFog)
				out.put(out.position(), st.fogColor[0]).put(out.position() + 1, st.fogColor[1]).put(out.position() + 2, st.fogColor[2])
					.put(out.position() + 3, st.fogColor[3]);
				return;
			default:
				float v = floatParam(pname); // lunar-compat: GL_ALPHA_TEST_REF and the other tracked scalars
				if (!Float.isNaN(v)) {
					out.put(out.position(), v);
					return;
				}
				warnOnce("glGetFloat 0x" + Integer.toHexString(pname));
				return;
		}
		int p = out.position();
		for (int i = 0; i < 16; i++) {
			out.put(p + i, m[i]);
		}
	}

	// ---- matrices

	public static void glMatrixMode(final int mode) {
		if (MGL.TR != null) MGL.tr("glMatrixMode", mode); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glMatrixMode(mode);
			}
		})) {
			return;
		}
		matrixMode = mode;
	}

	public static void glLoadIdentity() {
		if (MGL.TR != null) MGL.tr("glLoadIdentity"); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glLoadIdentity();
			}
		})) {
			return;
		}
		identity(mat());
	}

	public static void glPushMatrix() {
		if (MGL.TR != null) MGL.tr("glPushMatrix"); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glPushMatrix();
			}
		})) {
			return;
		}
		switch (matrixMode) {
			case 0x1701:
				if (prTop + 1 < prStack.length) {
					System.arraycopy(prStack[prTop], 0, prStack[++prTop], 0, 16);
				}
				break;
			case 0x1702:
				if (texTop[fx()] + 1 < 16) {
					System.arraycopy(texStack[fx()][texTop[fx()]], 0, texStack[fx()][++texTop[fx()]], 0, 16);
				}
				break;
			default:
				if (mvTop + 1 < mvStack.length) {
					System.arraycopy(mvStack[mvTop], 0, mvStack[++mvTop], 0, 16);
				}
		}
	}

	public static void glPopMatrix() {
		if (MGL.TR != null) MGL.tr("glPopMatrix"); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glPopMatrix();
			}
		})) {
			return;
		}
		dirty |= matrixMode == 0x1701 || matrixMode == 0x1702 ? D_PT : D_XF;
		switch (matrixMode) {
			case 0x1701: if (prTop > 0) prTop--; break;
			case 0x1702: if (texTop[fx()] > 0) texTop[fx()]--; break;
			default: if (mvTop > 0) mvTop--;
		}
	}

	public static void glTranslatef(final float x, final float y, final float z) {
		if (MGL.TR != null) MGL.tr("glTranslatef", x, y, z); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glTranslatef(x, y, z);
			}
		})) {
			return;
		}
		float[] m = mat();
		for (int r = 0; r < 4; r++) {
			m[12 + r] += m[r] * x + m[4 + r] * y + m[8 + r] * z;
		}
	}

	public static void glTranslated(double x, double y, double z) {
		if (MGL.TR != null) MGL.tr("glTranslated", x, y, z); // lunar-trace
		glTranslatef((float)x, (float)y, (float)z);
	}

	public static void glScalef(final float x, final float y, final float z) {
		if (MGL.TR != null) MGL.tr("glScalef", x, y, z); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glScalef(x, y, z);
			}
		})) {
			return;
		}
		float[] m = mat();
		for (int r = 0; r < 4; r++) {
			m[r] *= x;
			m[4 + r] *= y;
			m[8 + r] *= z;
		}
	}

	public static void glScaled(double x, double y, double z) {
		if (MGL.TR != null) MGL.tr("glScaled", x, y, z); // lunar-trace
		glScalef((float)x, (float)y, (float)z);
	}

	public static void glRotatef(final float angle, final float ax, final float ay, final float az) {
		if (MGL.TR != null) MGL.tr("glRotatef", angle, ax, ay, az); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glRotatef(angle, ax, ay, az);
			}
		})) {
			return;
		}
		if (angle == 0) {
			return; // lunar-cpu: the matrix below is exactly the identity (cos 1, sin 0)
		}
		if ((ay == 0 ? 0 : 1) + (ax == 0 ? 0 : 1) + (az == 0 ? 0 : 1) == 1 && Math.abs(ax + ay + az) == 1) {
			rotateAxis(angle, ax, ay, az);
			return;
		}
		float len = (float)Math.sqrt(ax * ax + ay * ay + az * az);
		if (len == 0) {
			return;
		}
		float x = ax / len, y = ay / len, z = az / len;
		double rad = Math.toRadians(angle);
		float c = (float)Math.cos(rad), s = (float)Math.sin(rad), t = 1 - c;
		float[] r = {
			x * x * t + c, y * x * t + z * s, x * z * t - y * s, 0,
			x * y * t - z * s, y * y * t + c, y * z * t + x * s, 0,
			x * z * t + y * s, y * z * t - x * s, z * z * t + c, 0,
			0, 0, 0, 1};
		multCur(r);
	}

	/**
	 * lunar-cpu: glRotatef about a coordinate axis (nearly all of them): the products of the general form below that are not
	 * multiplied by zero, in the same order, so the result has the same bits (a zero may differ in sign).
	 */
	private static void rotateAxis(float angle, float ax, float ay, float az) {
		double rad = Math.toRadians(angle);
		float c = (float)Math.cos(rad), s = (float)Math.sin(rad), k = 1 - c + c;
		float[] m = mat();
		int i = ax != 0 ? 4 : ay != 0 ? 8 : 0, j = ax != 0 ? 8 : ay != 0 ? 0 : 4, a = ax != 0 ? 0 : ay != 0 ? 4 : 8; // axis columns i -> j, axis a
		s *= ax + ay + az;
		for (int r = 0; r < 4; r++) {
			float p = m[i + r], q = m[j + r];
			m[i + r] = p * c + q * s;
			m[j + r] = q * c - p * s;
			m[a + r] *= k;
		}
	}

	public static void glMultMatrix(FloatBuffer m) {
		if (MGL.TR != null) MGL.tr("glMultMatrix", m); // lunar-trace
		final float[] v = floats(m, 16);
		if (rec != null && record(new Op() {
			public void run() {
				multCur(v);
			}
		})) {
			return;
		}
		multCur(v);
	}

	public static void glOrtho(final double l, final double r, final double b, final double t, final double n, final double f) {
		if (MGL.TR != null) MGL.tr("glOrtho", l, r, b, t, n, f); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glOrtho(l, r, b, t, n, f);
			}
		})) {
			return;
		}
		float[] o = new float[16];
		o[0] = (float)(2 / (r - l));
		o[5] = (float)(2 / (t - b));
		o[10] = (float)(-2 / (f - n));
		o[12] = (float)(-(r + l) / (r - l));
		o[13] = (float)(-(t + b) / (t - b));
		o[14] = (float)(-(f + n) / (f - n));
		o[15] = 1;
		multCur(o);
	}

	/** org.lwjgl.util.glu.Project / GLU.gluPerspective: GLU lives in LWJGL (not transformed), so its own GL calls are redirected here. */
	public static void gluPerspective(float fovy, float aspect, float zNear, float zFar) {
		if (MGL.TR != null) MGL.tr("gluPerspective", fovy, aspect, zNear, zFar); // lunar-trace
		float f = (float)(1 / Math.tan(Math.toRadians(fovy) / 2));
		float[] p = new float[16];
		p[0] = f / aspect;
		p[5] = f;
		p[10] = (zFar + zNear) / (zNear - zFar);
		p[11] = -1;
		p[14] = 2 * zFar * zNear / (zNear - zFar);
		multCur(p);
	}

	// ---- lighting and fog

	public static void glLight(int light, int pname, FloatBuffer params) {
		if (MGL.TR != null) MGL.tr("glLight", light, pname, params); // lunar-trace
		if (pname == 0x1202 && rec == null) {
			return; // GL_SPECULAR, which light() does not use: a quarter of the calls
		}
		final int l = light, pn = pname;
		final float[] v = params4(params);
		if (rec != null && record(new Op() {
			public void run() {
				light(l, pn, v);
			}
		})) {
			return;
		}
		light(l, pn, v);
	}

	private static void light(int light, int pname, float[] v) {
		if (light != 0x4000 && light != 0x4001) {
			return;
		}
		boolean l0 = light == 0x4000;
		switch (pname) {
			case 0x1203: { // GL_POSITION, stored in eye space
				float[] m = mvStack[mvTop];
				float[] d = lightDir;
				for (int r = 0; r < 3; r++) {
					d[r] = m[r] * v[0] + m[4 + r] * v[1] + m[8 + r] * v[2] + m[12 + r] * v[3];
				}
				float len = (float)Math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]);
				if (len > 0) {
					d[0] /= len;
					d[1] /= len;
					d[2] /= len;
				}
				setLight(l0 ? st.l0dir : st.l1dir, d, 3);
				break;
			}
			case 0x1201: setLight(l0 ? st.l0diff : st.l1diff, v, 4); break;
			case 0x1200: setLight(l0 ? st.l0amb : st.l1amb, v, 4); break;
			default:
		}
	}

	private static final float[] lightDir = new float[3];

	/** lunar-cpu: entity code sets all of the lighting for every chest and item, nearly always to what it is already. */
	private static void setLight(float[] to, float[] v, int n) {
		for (int i = 0; i < n; i++) {
			if (Float.floatToRawIntBits(to[i]) != Float.floatToRawIntBits(v[i])) {
				System.arraycopy(v, 0, to, 0, n);
				dirty |= D_VS;
				return;
			}
		}
	}

	public static void glLightModel(int pname, FloatBuffer params) {
		if (MGL.TR != null) MGL.tr("glLightModel", pname, params); // lunar-trace
		final float[] v = params4(params);
		if (pname != 0xB53) {
			return;
		}
		if (rec != null && record(new Op() {
			public void run() {
				System.arraycopy(v, 0, st.modelAmb, 0, 4);
				dirty |= D_VS;
			}
		})) {
			return;
		}
		setLight(st.modelAmb, v, 4);
	}

	public static void glFogi(int pname, int param) {
		if (MGL.TR != null) MGL.tr("glFogi", pname, param); // lunar-trace
		fog(pname, param);
	}

	public static void glFogf(int pname, float param) {
		if (MGL.TR != null) MGL.tr("glFogf", pname, param); // lunar-trace
		fog(pname, param);
	}

	private static void fog(final int pname, final float v) {
		if (rec != null && record(new Op() {
			public void run() {
				fog(pname, v);
			}
		})) {
			return;
		}
		dirty |= D_FS;
		switch (pname) {
			case 0xB65: st.fogMode = (int)v; break;
			case 0xB62: st.fogDensity = v; break;
			case 0xB63: st.fogStart = v; break;
			case 0xB64: st.fogEnd = v; break;
			default:
		}
	}

	public static void glFog(int pname, FloatBuffer params) {
		if (MGL.TR != null) MGL.tr("glFog", pname, params); // lunar-trace
		if (pname == 0xB66) {
			final float[] v = params4(params);
			if (rec != null && record(new Op() {
				public void run() {
					System.arraycopy(v, 0, st.fogColor, 0, 4);
					dirty |= D_FS;
				}
			})) {
				return;
			}
			System.arraycopy(v, 0, st.fogColor, 0, 4);
			dirty |= D_FS;
		} else {
			fog(pname, params.get(params.position()));
		}
	}

	// ---- current vertex attributes and immediate mode

	public static void glColor4f(final float r, final float g, final float b, final float a) {
		if (MGL.TR != null) MGL.tr("glColor4f", r, g, b, a); // lunar-trace
		if (rec != null && immMode < 0 && record(new Op() {
			public void run() {
				glColor4f(r, g, b, a);
			}
		})) {
			return;
		}
		color[0] = r;
		color[1] = g;
		color[2] = b;
		color[3] = a;
		dirty |= D_CONST;
	}

	public static void glColor3ub(byte r, byte g, byte b) {
		if (MGL.TR != null) MGL.tr("glColor3ub", r, g, b); // lunar-trace
		glColor4f((r & 255) / 255f, (g & 255) / 255f, (b & 255) / 255f, 1);
	}

	// lunar-compat: the other GL11 current-color entry points, all through glColor4f (display lists, MGL.color).
	public static void glColor4ub(byte r, byte g, byte b, byte a) {
		if (MGL.TR != null) MGL.tr("glColor4ub", r, g, b, a); // lunar-trace
		glColor4f((r & 255) / 255f, (g & 255) / 255f, (b & 255) / 255f, (a & 255) / 255f);
	}

	public static void glColor4d(double r, double g, double b, double a) {
		if (MGL.TR != null) MGL.tr("glColor4d", r, g, b, a); // lunar-trace
		glColor4f((float)r, (float)g, (float)b, (float)a);
	}

	public static void glColor3d(double r, double g, double b) {
		if (MGL.TR != null) MGL.tr("glColor3d", r, g, b); // lunar-trace
		glColor4f((float)r, (float)g, (float)b, 1);
	}

	public static void glNormal3f(final float x, final float y, final float z) {
		if (MGL.TR != null) MGL.tr("glNormal3f", x, y, z); // lunar-trace
		if (rec != null && immMode < 0 && record(new Op() {
			public void run() {
				glNormal3f(x, y, z);
			}
		})) {
			return;
		}
		normal[0] = x;
		normal[1] = y;
		normal[2] = z;
		dirty |= D_CONST;
	}

	public static void glTexCoord2f(final float s, final float t) {
		if (MGL.TR != null) MGL.tr("glTexCoord2f", s, t); // lunar-trace
		if (rec != null && immMode < 0 && record(new Op() {
			public void run() {
				glTexCoord2f(s, t);
			}
		})) {
			return;
		}
		tc0[0] = s;
		tc0[1] = t;
		dirty |= D_CONST;
	}

	public static void glMultiTexCoord2f(final int target, final float s, final float t) {
		if (MGL.TR != null) MGL.tr("glMultiTexCoord2f", target, s, t); // lunar-trace
		if (rec != null && immMode < 0 && record(new Op() {
			public void run() {
				glMultiTexCoord2f(target, s, t);
			}
		})) {
			return;
		}
		float[] tc = target == 0x84C1 ? tc1 : target == 0x84C0 ? tc0 : null;
		if (tc != null) {
			tc[0] = s;
			tc[1] = t;
			dirty |= D_CONST;
		}
	}

	public static void glMultiTexCoord2fARB(int target, float s, float t) {
		if (MGL.TR != null) MGL.tr("glMultiTexCoord2fARB", target, s, t); // lunar-trace
		glMultiTexCoord2f(target, s, t);
	}

	public static void glBegin(int mode) {
		if (MGL.TR != null) MGL.tr("glBegin", mode); // lunar-trace
		immMode = mode;
		immCount = 0;
		imm.clear();
	}

	public static void glVertex2f(float x, float y) {
		if (MGL.TR != null) MGL.tr("glVertex2f", x, y); // lunar-trace
		vertex(x, y, 0);
	}

	public static void glVertex3f(float x, float y, float z) {
		if (MGL.TR != null) MGL.tr("glVertex3f", x, y, z); // lunar-trace
		vertex(x, y, z);
	}

	private static final int[] IMM_FMT = {30, 9, 29, 29, 12}, IMM_OFF = {0, 12, 16, 24, 32};

	public static void glEnd() {
		if (MGL.TR != null) MGL.tr("glEnd"); // lunar-trace
		int mode = immMode;
		immMode = -1;
		if (immCount == 0) {
			return;
		}
		if (mode == 5 && immCount == 4) { // a 4-vertex strip (font glyph) is a quad: swap the last two vertices
			for (int i = 0; i < 36; i++) {
				byte t = imm.get(72 + i);
				imm.put(72 + i, imm.get(108 + i));
				imm.put(108 + i, t);
			}
			mode = 7;
		}
		submit(mode, immCount, 36, IMM_FMT, IMM_OFF, address(imm) - imm.position());
	}

	// ---- client arrays

	private static int arrayIndex(int cap) {
		switch (cap) {
			case 0x8074: return POS;
			case 0x8076: return COL;
			case 0x8075: return NRM;
			case 0x8078: return clientUnit == 0 ? TEX0 : clientUnit == 1 ? TEX1 : -1;
			default: return -1;
		}
	}

	public static void glEnableClientState(int cap) {
		if (MGL.TR != null) MGL.tr("glEnableClientState", cap); // lunar-trace
		int i = arrayIndex(cap);
		if (i >= 0) {
			arrOn[i] = true;
		}
	}

	public static void glDisableClientState(int cap) {
		if (MGL.TR != null) MGL.tr("glDisableClientState", cap); // lunar-trace
		int i = arrayIndex(cap);
		if (i >= 0) {
			arrOn[i] = false;
		}
	}

	public static void glClientActiveTexture(int texture) {
		if (MGL.TR != null) MGL.tr("glClientActiveTexture", texture); // lunar-trace
		clientUnit = Math.max(0, Math.min(UNITS - 1, texture - 0x84C0));
	}

	public static void glClientActiveTextureARB(int texture) {
		if (MGL.TR != null) MGL.tr("glClientActiveTextureARB", texture); // lunar-trace
		glClientActiveTexture(texture);
	}

	public static void glVertexPointer(int size, int type, int stride, ByteBuffer pointer) {
		if (MGL.TR != null) MGL.tr("glVertexPointer", size, type, stride, pointer); // lunar-trace
		setPointer(POS, size, type, stride, address(pointer), 0);
	}

	public static void glVertexPointer(int size, int type, int stride, long offset) {
		if (MGL.TR != null) MGL.tr("glVertexPointer", size, type, stride, offset); // lunar-trace
		setPointer(POS, size, type, stride, offset, arrayBuffer);
	}

	public static void glColorPointer(int size, int type, int stride, ByteBuffer pointer) {
		if (MGL.TR != null) MGL.tr("glColorPointer", size, type, stride, pointer); // lunar-trace
		setPointer(COL, size, type, stride, address(pointer), 0);
	}

	public static void glColorPointer(int size, int type, int stride, long offset) {
		if (MGL.TR != null) MGL.tr("glColorPointer", size, type, stride, offset); // lunar-trace
		setPointer(COL, size, type, stride, offset, arrayBuffer);
	}

	public static void glTexCoordPointer(int size, int type, int stride, ByteBuffer pointer) {
		if (MGL.TR != null) MGL.tr("glTexCoordPointer", size, type, stride, pointer); // lunar-trace
		if (clientUnit > 1) {
			return;
		}
		setPointer(clientUnit == 0 ? TEX0 : TEX1, size, type, stride, address(pointer), 0);
	}

	public static void glTexCoordPointer(int size, int type, int stride, long offset) {
		if (MGL.TR != null) MGL.tr("glTexCoordPointer", size, type, stride, offset); // lunar-trace
		if (clientUnit > 1) {
			return;
		}
		setPointer(clientUnit == 0 ? TEX0 : TEX1, size, type, stride, offset, arrayBuffer);
	}

	public static void glNormalPointer(int type, int stride, ByteBuffer pointer) {
		if (MGL.TR != null) MGL.tr("glNormalPointer", type, stride, pointer); // lunar-trace
		setPointer(NRM, 3, type, stride, address(pointer), 0);
	}

	public static void glNormalPointer(int type, int stride, long offset) {
		if (MGL.TR != null) MGL.tr("glNormalPointer", type, stride, offset); // lunar-trace
		setPointer(NRM, 3, type, stride, offset, arrayBuffer);
	}

	// Older LWJGL overloads (1.7.10): type implied by the buffer.
	public static void glVertexPointer(int size, int stride, FloatBuffer pointer) {
		if (MGL.TR != null) MGL.tr("glVertexPointer", size, stride, pointer); // lunar-trace
		setPointer(POS, size, 0x1406, stride, address(pointer), 0);
	}

	public static void glColorPointer(int size, boolean unsigned, int stride, ByteBuffer pointer) {
		if (MGL.TR != null) MGL.tr("glColorPointer", size, unsigned, stride, pointer); // lunar-trace
		setPointer(COL, size, unsigned ? 0x1401 : 0x1400, stride, address(pointer), 0);
	}

	public static void glNormalPointer(int stride, ByteBuffer pointer) {
		if (MGL.TR != null) MGL.tr("glNormalPointer", stride, pointer); // lunar-trace
		setPointer(NRM, 3, 0x1400, stride, address(pointer), 0);
	}

	public static void glTexCoordPointer(int size, int stride, FloatBuffer pointer) {
		if (MGL.TR != null) MGL.tr("glTexCoordPointer", size, stride, pointer); // lunar-trace
		if (clientUnit <= 1) {
			setPointer(clientUnit == 0 ? TEX0 : TEX1, size, 0x1406, stride, address(pointer), 0);
		}
	}

	public static void glTexCoordPointer(int size, int stride, ShortBuffer pointer) {
		if (MGL.TR != null) MGL.tr("glTexCoordPointer", size, stride, pointer); // lunar-trace
		if (clientUnit <= 1) {
			setPointer(clientUnit == 0 ? TEX0 : TEX1, size, 0x1402, stride, address(pointer), 0);
		}
	}

	public static void glCallLists(IntBuffer lists) {
		if (MGL.TR != null) MGL.tr("glCallLists", lists); // lunar-trace
		for (int i = lists.position(); i < lists.limit(); i++) {
			glCallList(lists.get(i));
		}
	}

	// Occlusion queries are not advertised; if asked anyway, everything is visible.
	public static void glGenQueriesARB(IntBuffer ids) {
		if (MGL.TR != null) MGL.tr("glGenQueriesARB", ids); // lunar-trace
	}

	public static void glBeginQueryARB(int target, int id) {
		if (MGL.TR != null) MGL.tr("glBeginQueryARB", target, id); // lunar-trace
	}

	public static void glEndQueryARB(int target) {
		if (MGL.TR != null) MGL.tr("glEndQueryARB", target); // lunar-trace
	}

	public static void glGetQueryObjectuARB(int id, int pname, IntBuffer out) {
		if (MGL.TR != null) MGL.tr("glGetQueryObjectuARB", id, pname, out); // lunar-trace
		out.put(out.position(), 1);
	}

	public static int glGetTexParameteri(int target, int pname) {
		if (MGL.TR != null) MGL.tr("glGetTexParameteri", target, pname); // lunar-trace
		Tex t = textures.get(bound[unit]);
		if (t == null) {
			return 0;
		}
		switch (pname) {
			case 0x2801: return t.minF;
			case 0x2800: return t.magF;
			case 0x2802: return t.wrapS;
			case 0x2803: return t.wrapT;
			case 0x813D: return t.maxLevel;
			default: return 0;
		}
	}

	public static float glGetTexParameterf(int target, int pname) {
		if (MGL.TR != null) MGL.tr("glGetTexParameterf", target, pname); // lunar-trace
		return glGetTexParameteri(target, pname);
	}

	public static void glDrawArrays(int mode, int first, int count) {
		if (MGL.TR != null) MGL.tr("glDrawArrays", mode, first, count); // lunar-trace
		drawArraysImpl(mode, first, count);
	}

	/**
	 * Indexed draw from the bound element array buffer. Lunar draws emote models with it (three vertex buffers, triangles,
	 * 32-bit indices); without it they were invisible. Not recorded into display lists.
	 */
	public static void glDrawElements(int mode, int count, int type, long offset) {
		if (MGL.TR != null) MGL.tr("glDrawElements", mode, count, type, offset); // lunar-trace
		int size = type == 0x1401 ? 1 : type == 0x1403 ? 2 : type == 0x1405 ? 4 : 0;
		Vbo v = vbos.get(elementBuffer);
		if (count <= 0) {
			return;
		}
		if (rec != null || size == 0 || v == null || v.buf == 0L || offset < 0L || offset % size != 0L || offset + (long)count * size > v.size) {
			warnOnce(rec != null ? "glDrawElements in a display list" : "glDrawElements without valid indices");
			return;
		}
		ByteBuffer ix = Objc.wrap(v.cpu + offset, (long)count * size).order(ByteOrder.nativeOrder()); // wrap: big-endian
		int max = 0;
		for (int i = 0; i < count; i++) {
			int k = index(ix, i, size);
			if (k < 0) {
				warnOnce("glDrawElements index over 2^31");
				return;
			}
			max = Math.max(max, k);
		}
		flushBatch();
		dGeneric = true;
		boolean program = Programs.current != null;
		if (!gatherArrays(0, max + 1, null) || !prepareDraw(program)) {
			return;
		}
		if (TR != null) trDraw(mode, count); // lunar-trace
		long base = bindVertices(program);
		long prim = mode == 0 ? 0 : mode == 1 ? 1 : mode == 2 || mode == 3 ? 2 : mode == 4 || mode == 6 || mode == 7 || mode == 9 ? 3 : 4;
		long buf = v.buf, at = offset, n = count, metalType = size == 2 ? 0L : 1L;
		boolean fan = mode == 6 || mode == 9, quads = mode == 7, loop = mode == 2;
		if (fan || quads || loop || size == 1) { // shapes or index types Metal does not have: written out as 32-bit indices
			n = fan ? (count - 2) * 3L : quads ? count / 4 * 6L : loop ? count + 1L : count;
			if (n <= 0L) {
				return;
			}
			alloc(n * 4L);
			for (int i = 0; i < n; i++) {
				int from = fan ? i % 3 == 0 ? 0 : i / 3 + i % 3 : quads ? i / 6 * 4 + QUAD[i % 6] : i == count ? 0 : i;
				rView.putInt((int)rOff + i * 4, index(ix, from, size));
			}
			buf = rBuf;
			at = rOff;
			metalType = 1L;
		} else { // as in gatherArrays: a later glBufferSubData must not change these indices
			long end = offset + (long)count * size;
			v.drawnLo = v.drawn ? Math.min(v.drawnLo, offset) : offset;
			v.drawnHi = v.drawn ? Math.max(v.drawnHi, end) : end;
			v.drawn = true;
		}
		drawCalls++;
		objc_msgSend(renc, S_DRAW_IDX_INST, prim, n, metalType, buf, at, 1L, base, 0L);
	}

	private static final int[] QUAD = {0, 1, 2, 0, 2, 3};

	private static int index(ByteBuffer b, int i, int size) {
		return size == 4 ? b.getInt(i * 4) : size == 2 ? b.getShort(i * 2) & 0xFFFF : b.get(i) & 0xFF;
	}

	// ---- display lists

	public static int glGenLists(int range) {
		if (MGL.TR != null) MGL.tr("glGenLists", range); // lunar-trace
		int base = nextList;
		nextList += range;
		return base;
	}

	public static void glNewList(int list, int mode) {
		if (MGL.TR != null) MGL.tr("glNewList", list, mode); // lunar-trace
		flushBatch();
		DList old = lists.remove(list);
		release(old);
		rec = new DList();
		rec.data = recData; // lunar-cpu: the last list's memory (Lunar compiles a list per new line of text; 64 KB zeroed each)
		if (recData != null) {
			((Buffer)recData).clear();
			recData = null;
		}
		recId = list;
	}

	public static void glEndList() {
		if (MGL.TR != null) MGL.tr("glEndList"); // lunar-trace
		DList l = rec;
		rec = null;
		if (l == null) {
			return;
		}
		if (l.data != null && l.data.position() > 0) {
			l.buf = objc_msgSend(device, sel("newBufferWithBytes:length:options:"), Objc.address(l.data), (long)l.data.position(), 0L);
		}
		recData = l.data;
		l.data = null;
		lists.put(recId, l);
	}

	public static void glCallList(final int list) {
		if (MGL.TR != null) MGL.tr("glCallList", list); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glCallList(list);
			}
		})) {
			return;
		}
		DList l = lists.get(list);
		if (l != null) {
			for (int i = 0, n = l.ops.size(); i < n; i++) {
				l.ops.get(i).run();
			}
		}
	}

	public static void glDeleteLists(int list, int range) {
		if (MGL.TR != null) MGL.tr("glDeleteLists", list, range); // lunar-trace
		for (int i = 0; i < range; i++) {
			release(lists.remove(list + i));
		}
	}

	private static void release(DList l) {
		if (l != null && l.buf != 0L) {
			send(l.buf, "release"); // command buffers retain what they use
			l.buf = 0L;
		}
	}

	// ---- textures

	public static int glGenTextures() {
		if (MGL.TR != null) MGL.tr("glGenTextures"); // lunar-trace
		return nextTex++;
	}

	public static void glDeleteTextures(int id) {
		if (MGL.TR != null) MGL.tr("glDeleteTextures", id); // lunar-trace
		flushBatch();
		flushClears();
		Tex t = textures.remove(id);
		unlend(t); // lunar-lend
		dirty |= D_TEX;
		if (t != null && t.mtl != 0L) {
			send(t.mtl, "release");
		}
	}

	public static void glBindTexture(final int target, final int id) {
		if (MGL.TR != null) MGL.tr("glBindTexture", target, id); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glBindTexture(target, id);
			}
		})) {
			return;
		}
		bound[unit] = id;
		dirty |= D_TEX;
	}

	public static void glActiveTexture(int texture) {
		if (MGL.TR != null) MGL.tr("glActiveTexture", texture); // lunar-trace
		unit = Math.max(0, Math.min(BIND_UNITS - 1, texture - 0x84C0));
	}

	public static void glActiveTextureARB(int texture) {
		if (MGL.TR != null) MGL.tr("glActiveTextureARB", texture); // lunar-trace
		glActiveTexture(texture);
	}

	public static void glTexParameteri(int target, int pname, int param) {
		if (MGL.TR != null) MGL.tr("glTexParameteri", target, pname, param); // lunar-trace
		if (Programs.current != null) {
			flushBatch();
		}
		Tex t = tex(bound[unit]);
		if (t == null) {
			return;
		}
		switch (pname) { // lunar-cpu: the value it has already keeps the sampler
			case 0x2801: if (t.minF == param) return; t.minF = param; break;
			case 0x2800: if (t.magF == param) return; t.magF = param; break;
			case 0x2802: if (t.wrapS == param) return; t.wrapS = param; break;
			case 0x2803: if (t.wrapT == param) return; t.wrapT = param; break;
			case 0x813D: t.maxLevel = param; break;
			case 0x884C: t.compareMode = param; t.compareSampler = 0L; return; // GL_TEXTURE_COMPARE_MODE
			case 0x884D: t.compareFunc = param; t.compareSampler = 0L; return; // GL_TEXTURE_COMPARE_FUNC
			case 0x84FE: t.aniso = Integer.highestOneBit(Math.max(1, Math.min(16, param))); t.compareSampler = 0L; break; // GL_TEXTURE_MAX_ANISOTROPY
			default: return;
		}
		t.sampler = 0L;
		dirty |= D_TEX;
	}

	public static void glTexParameterf(int target, int pname, float param) {
		if (MGL.TR != null) MGL.tr("glTexParameterf", target, pname, param); // lunar-trace
		glTexParameteri(target, pname, (int)param);
	}

	public static void glTexEnvi(final int target, final int pname, final int param) {
		if (MGL.TR != null) MGL.tr("glTexEnvi", target, pname, param); // lunar-trace
		if (rec != null && record(new Op() {
			public void run() {
				glTexEnvi(target, pname, param);
			}
		})) {
			return;
		}
		dirty |= D_FS;
		if (pname == 0x2200) {
			st.env[fx()] = param;
		} else if (pname == 0x8571) {
			st.comb[fx()] = param;
		}
	}

	public static void glTexEnvf(int target, int pname, float param) {
		if (MGL.TR != null) MGL.tr("glTexEnvf", target, pname, param); // lunar-trace
		glTexEnvi(target, pname, (int)param);
	}

	public static void glPolygonMode(int face, int mode) {
		if (MGL.TR != null) MGL.tr("glPolygonMode", face, mode); // lunar-trace
	}

	public static void glTexEnv(int target, int pname, FloatBuffer params) {
		if (MGL.TR != null) MGL.tr("glTexEnv", target, pname, params); // lunar-trace
		if (pname == 0x2201) {
			final float[] v = params4(params);
			final int u = fx();
			if (rec != null && record(new Op() {
				public void run() {
					System.arraycopy(v, 0, st.envColor[u], 0, 4);
					dirty |= D_FS;
				}
			})) {
				return;
			}
			System.arraycopy(v, 0, st.envColor[u], 0, 4);
			dirty |= D_FS;
		}
	}

	public static void glPixelStorei(int pname, int param) {
		if (MGL.TR != null) MGL.tr("glPixelStorei", pname, param); // lunar-trace
		// lunar-compat: remembered for texture uploads, the ByteBuffer glReadPixels and glGetInteger. As in GL, a value that is
		// not valid (alignment other than 1, 2, 4, 8; a negative length or skip) is GL_INVALID_VALUE and changes nothing.
		boolean alignment = param == 1 || param == 2 || param == 4 || param == 8;
		switch (pname) {
			case 0xCF5: if (alignment) unpackAlignment = param; break; // GL_UNPACK_ALIGNMENT
			case 0xCF2: if (param >= 0) unpackRowLength = param; break; // GL_UNPACK_ROW_LENGTH
			case 0xCF4: if (param >= 0) unpackSkipPixels = param; break; // GL_UNPACK_SKIP_PIXELS
			case 0xCF3: if (param >= 0) unpackSkipRows = param; break; // GL_UNPACK_SKIP_ROWS
			case 0xD05: if (alignment) packAlignment = param; break; // GL_PACK_ALIGNMENT
			default:
		}
	}

	public static void glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, ByteBuffer pixels) {
		if (MGL.TR != null) MGL.tr("glTexImage2D", target, level, internalformat, width, height, border, format, type, pixels); // lunar-trace
		texImage(target, level, internalformat, width, height, format, type, pixels);
	}

	public static void glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, FloatBuffer pixels) {
		if (MGL.TR != null) MGL.tr("glTexImage2D", target, level, internalformat, width, height, border, format, type, pixels); // lunar-trace
		texImage(target, level, internalformat, width, height, format, type, null); // float data: render targets (null) only
	}

	public static void glTexImage2D(int target, int level, int internalformat, int width, int height, int border, int format, int type, IntBuffer pixels) {
		if (MGL.TR != null) MGL.tr("glTexImage2D", target, level, internalformat, width, height, border, format, type, pixels); // lunar-trace
		texImage(target, level, internalformat, width, height, format, type, pixels);
	}

	public static void glTexSubImage2D(int target, int level, int x, int y, int width, int height, int format, int type, IntBuffer pixels) {
		if (MGL.TR != null) MGL.tr("glTexSubImage2D", target, level, x, y, width, height, format, type, pixels); // lunar-trace
		texSubImage(level, x, y, width, height, format, type, pixels);
	}

	public static int glGetTexLevelParameteri(int target, int level, int pname) {
		if (MGL.TR != null) MGL.tr("glGetTexLevelParameteri", target, level, pname); // lunar-trace
		if (target == 0x8064) {
			return pname == 0x1000 ? proxyW : pname == 0x1001 ? proxyH : 0;
		}
		Tex t = textures.get(bound[unit]);
		if (t == null) {
			return 0;
		}
		return pname == 0x1000 ? Math.max(1, t.w >> level) : pname == 0x1001 ? Math.max(1, t.h >> level) : 0;
	}

	public static void glGetTexImage(int target, int level, int format, int type, IntBuffer pixels) {
		if (MGL.TR != null) MGL.tr("glGetTexImage", target, level, format, type, pixels); // lunar-trace
		Tex t = textures.get(bound[unit]);
		if (t != null) {
			readback(t.mtl, level, 0, 0, Math.max(1, t.w >> level), Math.max(1, t.h >> level), address(pixels), format == 0x1908);
		}
	}

	public static void glReadPixels(int x, int y, int width, int height, int format, int type, IntBuffer pixels) {
		if (MGL.TR != null) MGL.tr("glReadPixels", x, y, width, height, format, type, pixels); // lunar-trace
		readback(fbColor(readFb), 0, x, y, width, height, address(pixels), format == 0x1908);
	}

	/** lunar-compat: Metal pixel format of the attachment fbColor(fb) returns (the window's target is BGRA8); 0 if none. */
	private static int fbColorFormat(int fb) {
		if (fb == 0) {
			return BGRA8;
		}
		Fbo f = fbos.get(fb);
		Tex t = f == null ? null : textures.get(f.color[f.read]);
		return t == null ? 0 : t.format;
	}

	/**
	 * lunar-compat: GL11.glReadPixels into a ByteBuffer, on the IntBuffer overload's path (a blocking readback of the read
	 * framebuffer's color attachment, GL row order). Formats GL_RGBA / GL_BGRA (4 bytes per pixel) and GL_RGB / GL_BGR (3)
	 * with type GL_UNSIGNED_BYTE (for the 4-byte formats also GL_UNSIGNED_INT_8_8_8_8_REV, the same bytes). Rows are padded
	 * to GL_PACK_ALIGNMENT. The part of the rectangle outside the attachment is left untouched (undefined in GL).
	 * GL_DEPTH_COMPONENT / GL_FLOAT goes to the FloatBuffer overload (1x1, last frame's value). The buffer's position is
	 * not moved. Anything else is reported as unsupported and the buffer is left as it was.
	 */
	public static void glReadPixels(int x, int y, int width, int height, int format, int type, ByteBuffer pixels) {
		if (MGL.TR != null) MGL.tr("glReadPixels", x, y, width, height, format, type, pixels); // lunar-trace
		if (format == 0x1902 && type == 0x1406) {
			glReadPixels(x, y, width, height, format, type, pixels.asFloatBuffer());
			return;
		}
		int bpp = format == 0x1908 || format == 0x80E1 ? 4 : format == 0x1907 || format == 0x80E0 ? 3 : 0;
		if (bpp == 0 || type != 0x1401 && !(bpp == 4 && type == 0x8367)) {
			unsupported("glReadPixels bytes 0x" + Integer.toHexString(format) + "/0x" + Integer.toHexString(type));
			return;
		}
		if (width <= 0 || height <= 0) {
			return;
		}
		long stride = ((long)width * bpp + packAlignment - 1) / packAlignment * packAlignment;
		if (pixels.remaining() < stride * (height - 1) + (long)width * bpp) {
			warnOnce("glReadPixels into a buffer that is too small");
			return;
		}
		long tex = fbColor(readFb);
		if (tex == 0L || fbColorFormat(readFb) != BGRA8) {
			warnOnce("glReadPixels bytes from a framebuffer without an 8-bit RGBA color attachment");
			return;
		}
		int x0 = Math.max(x, 0), y0 = Math.max(y, 0);
		int x1 = (int)Math.min((long)x + width, send(tex, "width")), y1 = (int)Math.min((long)y + height, send(tex, "height"));
		if (x1 <= x0 || y1 <= y0) {
			return;
		}
		int cw = x1 - x0, ch = y1 - y0, base = pixels.position();
		boolean rgbOrder = format == 0x1908 || format == 0x1907; // else BGRA order, the attachment's own
		if (bpp == 4 && cw == width && ch == height && stride == width * 4L && pixels.isDirect()) {
			readback(tex, 0, x, y, width, height, address(pixels), rgbOrder); // exactly the IntBuffer overload's path
			return;
		}
		// clipped, 3-byte or padded rows, or a heap buffer: read the visible part, then place it row by row
		if (readScratch == null || readScratch.capacity() < cw * ch * 4) {
			readScratch = ByteBuffer.allocateDirect(cw * ch * 4);
		}
		ByteBuffer px = readScratch;
		readback(tex, 0, x0, y0, cw, ch, Objc.address(px), rgbOrder);
		for (int row = 0; row < ch; row++) {
			int s = row * cw * 4, d = base + (int)((row + y0 - y) * stride) + (x0 - x) * bpp;
			for (int col = 0; col < cw; col++, s += 4, d += bpp) {
				pixels.put(d, px.get(s)).put(d + 1, px.get(s + 1)).put(d + 2, px.get(s + 2));
				if (bpp == 4) {
					pixels.put(d + 3, px.get(s + 3));
				}
			}
		}
	}

	private static ByteBuffer readScratch; // lunar-compat: reused by the ByteBuffer glReadPixels (kept reachable while read)

	public static void glCopyTexSubImage2D(int target, int level, int xoffset, int yoffset, int x, int y, int width, int height) {
		if (MGL.TR != null) MGL.tr("glCopyTexSubImage2D", target, level, xoffset, yoffset, x, y, width, height); // lunar-trace
		flushBatch();
		Tex t = textures.get(bound[unit]);
		own(t, false); // lunar-lend
		long src = t != null && t.format == DEPTH32F ? fbDepth(readFb) : fbColor(readFb); // depth textures copy the depth buffer
		if (t == null || t.mtl == 0L || src == 0L || width <= 0 || height <= 0) {
			return;
		}
		Objc.texToTex(blit(), src, x, y, width, height, t.mtl, level, xoffset, yoffset);
	}

	// ================================================================ GL15 / ARB vertex buffer objects

	public static int glGenBuffers() {
		if (MGL.TR != null) MGL.tr("glGenBuffers"); // lunar-trace
		return nextBuffer++;
	}

	// lunar-compat: the GL_ELEMENT_ARRAY_BUFFER binding. Kept so glGetInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING) round-trips
	// and glBufferData/glBufferSubData on that target have a buffer to fill. glDrawElements reads its indices from it.
	private static int elementBuffer;

	public static void glBindBuffer(int target, int buffer) {
		if (MGL.TR != null) MGL.tr("glBindBuffer", target, buffer); // lunar-trace
		if (target == 0x8892) {
			arrayBuffer = buffer;
		} else if (target == 0x8893) { // lunar-compat
			elementBuffer = buffer;
		}
	}

	public static void glBufferData(int target, ByteBuffer data, int usage) {
		if (MGL.TR != null) MGL.tr("glBufferData", target, data, usage); // lunar-trace
		// lunar-compat: same behaviour as before for GL_ARRAY_BUFFER, now through bufferData (shared with the new overloads).
		bufferData(target, data != null && data.remaining() > 0 ? address(data) : 0L, data != null ? data.remaining() : 0L);
	}

	/** lunar-compat: the buffer object bound to a glBufferData/glBufferSubData target, 0 if none or the target is not modelled. */
	private static int boundBuffer(int target) {
		if (target == 0x8892) {
			return arrayBuffer;
		}
		if (target == 0x8893) {
			return elementBuffer;
		}
		warnOnce("buffer target 0x" + Integer.toHexString(target));
		return 0;
	}

	/**
	 * lunar-compat: glBufferData. Replaces the bound buffer's storage with a new shared-storage MTLBuffer of len bytes,
	 * copied from src, or zero-filled when src is 0 (glBufferData(target, size, usage): GL leaves that undefined). The old
	 * MTLBuffer is only released: command buffers retain what earlier draws used. len 0 leaves the buffer without storage.
	 */
	private static void bufferData(int target, long src, long len) {
		int id = boundBuffer(target);
		if (id == 0) {
			return;
		}
		Vbo v = vbos.get(id);
		if (v == null) {
			vbos.put(id, v = new Vbo());
		}
		if (v.buf != 0L) {
			send(v.buf, "release");
			v.buf = 0L;
		}
		v.size = 0L;
		v.drawn = false;
		if (len > 0L) {
			v.buf = src != 0L ? objc_msgSend(device, sel("newBufferWithBytes:length:options:"), src, len, 0L)
				: objc_msgSend(device, sel("newBufferWithLength:options:"), len, 0L);
			v.cpu = send(v.buf, "contents");
			v.size = len;
		}
	}

	/**
	 * lunar-compat: glBufferSubData. Writes len bytes at offset into the bound buffer's CPU-visible contents (Vbo.cpu),
	 * which is the memory draws read (Vbo.buf). Metal reads that memory when the GPU runs a draw, not when it is encoded,
	 * so if the update overlaps bytes that a draw encoded from this MTLBuffer reads (Vbo.drawnLo/drawnHi), the buffer is
	 * first replaced by a copy and the update goes into the copy: earlier draws keep the old contents, as in GL. Updates
	 * of bytes no draw has read (appending to a streaming buffer) go in place. Out-of-range updates are dropped
	 * (GL_INVALID_VALUE).
	 */
	private static void bufferSubData(int target, long offset, long src, long len) {
		int id = boundBuffer(target);
		Vbo v = id == 0 ? null : vbos.get(id);
		if (v == null || v.buf == 0L || src == 0L || len <= 0L) {
			return;
		}
		if (offset < 0L || offset + len > v.size) {
			warnOnce("glBufferSubData outside the buffer's storage");
			return;
		}
		if (v.drawn && offset < v.drawnHi && offset + len > v.drawnLo) {
			long copy = objc_msgSend(device, sel("newBufferWithBytes:length:options:"), v.cpu, v.size, 0L);
			send(v.buf, "release");
			v.buf = copy;
			v.cpu = send(copy, "contents");
			v.drawn = false;
		}
		Objc.memcpy(v.cpu + offset, src, len);
	}

	/** lunar-compat: byte length of a buffer's remaining elements. */
	private static long bufferBytes(Buffer b) {
		int elem = b instanceof ByteBuffer ? 1 : b instanceof ShortBuffer ? 2 : b instanceof DoubleBuffer || b instanceof LongBuffer ? 8 : 4;
		return (long)b.remaining() * elem;
	}

	/** lunar-compat: native address of a direct buffer's first remaining element; 0 if null, empty or not direct. */
	private static long directAddress(Buffer b) {
		if (b == null || b.remaining() == 0) {
			return 0L;
		}
		if (!b.isDirect()) { // LWJGL itself rejects these
			warnOnce("non-direct buffer passed to a buffer object call");
			return 0L;
		}
		return address(b);
	}

	// lunar-compat: GL15.glBufferData(target, size, usage) allocates storage without data; the typed-buffer overloads.
	public static void glBufferData(int target, long size, int usage) {
		if (MGL.TR != null) MGL.tr("glBufferData", target, size, usage); // lunar-trace
		bufferData(target, 0L, size);
	}

	public static void glBufferData(int target, FloatBuffer data, int usage) {
		if (MGL.TR != null) MGL.tr("glBufferData", target, data, usage); // lunar-trace
		bufferData(target, directAddress(data), data != null ? bufferBytes(data) : 0L);
	}

	public static void glBufferData(int target, IntBuffer data, int usage) {
		if (MGL.TR != null) MGL.tr("glBufferData", target, data, usage); // lunar-trace
		bufferData(target, directAddress(data), data != null ? bufferBytes(data) : 0L);
	}

	public static void glBufferData(int target, ShortBuffer data, int usage) {
		if (MGL.TR != null) MGL.tr("glBufferData", target, data, usage); // lunar-trace
		bufferData(target, directAddress(data), data != null ? bufferBytes(data) : 0L);
	}

	public static void glBufferData(int target, DoubleBuffer data, int usage) {
		if (MGL.TR != null) MGL.tr("glBufferData", target, data, usage); // lunar-trace
		bufferData(target, directAddress(data), data != null ? bufferBytes(data) : 0L);
	}

	// lunar-compat: GL15.glBufferSubData(target, offset, data): data's remaining elements, at byte offset.
	public static void glBufferSubData(int target, long offset, ByteBuffer data) {
		if (MGL.TR != null) MGL.tr("glBufferSubData", target, offset, data); // lunar-trace
		bufferSubData(target, offset, directAddress(data), data != null ? bufferBytes(data) : 0L);
	}

	public static void glBufferSubData(int target, long offset, FloatBuffer data) {
		if (MGL.TR != null) MGL.tr("glBufferSubData", target, offset, data); // lunar-trace
		bufferSubData(target, offset, directAddress(data), data != null ? bufferBytes(data) : 0L);
	}

	public static void glBufferSubData(int target, long offset, IntBuffer data) {
		if (MGL.TR != null) MGL.tr("glBufferSubData", target, offset, data); // lunar-trace
		bufferSubData(target, offset, directAddress(data), data != null ? bufferBytes(data) : 0L);
	}

	public static void glBufferSubData(int target, long offset, ShortBuffer data) {
		if (MGL.TR != null) MGL.tr("glBufferSubData", target, offset, data); // lunar-trace
		bufferSubData(target, offset, directAddress(data), data != null ? bufferBytes(data) : 0L);
	}

	public static void glBufferSubData(int target, long offset, DoubleBuffer data) {
		if (MGL.TR != null) MGL.tr("glBufferSubData", target, offset, data); // lunar-trace
		bufferSubData(target, offset, directAddress(data), data != null ? bufferBytes(data) : 0L);
	}

	public static void glBufferDataARB(int target, long size, int usage) {
		if (MGL.TR != null) MGL.tr("glBufferDataARB", target, size, usage); // lunar-trace
		glBufferData(target, size, usage);
	}

	public static void glBufferSubDataARB(int target, long offset, ByteBuffer data) {
		if (MGL.TR != null) MGL.tr("glBufferSubDataARB", target, offset, data); // lunar-trace
		glBufferSubData(target, offset, data);
	}

	public static void glDeleteBuffers(int buffer) {
		if (MGL.TR != null) MGL.tr("glDeleteBuffers", buffer); // lunar-trace
		Vbo v = vbos.remove(buffer);
		if (v != null && v.buf != 0L) {
			send(v.buf, "release");
		}
	}

	public static int glGenBuffersARB() {
		if (MGL.TR != null) MGL.tr("glGenBuffersARB"); // lunar-trace
		return glGenBuffers();
	}

	public static void glBindBufferARB(int target, int buffer) {
		if (MGL.TR != null) MGL.tr("glBindBufferARB", target, buffer); // lunar-trace
		glBindBuffer(target, buffer);
	}

	public static void glBufferDataARB(int target, ByteBuffer data, int usage) {
		if (MGL.TR != null) MGL.tr("glBufferDataARB", target, data, usage); // lunar-trace
		glBufferData(target, data, usage);
	}

	public static void glDeleteBuffersARB(int buffer) {
		if (MGL.TR != null) MGL.tr("glDeleteBuffersARB", buffer); // lunar-trace
		glDeleteBuffers(buffer);
	}

	// ================================================================ GL30 / ARB / EXT framebuffer objects

	public static int glGenFramebuffers() {
		if (MGL.TR != null) MGL.tr("glGenFramebuffers"); // lunar-trace
		fbos.put(nextFbo, new Fbo());
		return nextFbo++;
	}

	public static void glBindFramebuffer(int target, int fb) {
		if (MGL.TR != null) MGL.tr("glBindFramebuffer", target, fb); // lunar-trace
		flushBatch();
		if (scaledFor >= 0 && fb == scaledFor) {
			fb = SCALED_FB; // render scale: the world draws into the smaller framebuffer
		}
		if (dev.graft.legacy.shaders.ShaderPipeline.active && fb == dev.graft.legacy.shaders.ShaderPipeline.mainFb) {
			fb = dev.graft.legacy.shaders.ShaderPipeline.gbufferFb; // shader pack: the world draws into the gbuffers
		}
		if (target != 0x8CA8) {
			drawFb = fb;
		}
		if (target != 0x8CA9) {
			readFb = fb;
		}
	}

	public static void glDeleteFramebuffers(int fb) {
		if (MGL.TR != null) MGL.tr("glDeleteFramebuffers", fb); // lunar-trace
		flushClears();
		fbos.remove(fb);
		if (encFb == fb) {
			endEncoders();
		}
	}

	public static int glCheckFramebufferStatus(int target) {
		if (MGL.TR != null) MGL.tr("glCheckFramebufferStatus", target); // lunar-trace
		return 0x8CD5; // GL_FRAMEBUFFER_COMPLETE
	}

	public static void glFramebufferTexture2D(int target, int attachment, int textarget, int texture, int level) {
		if (MGL.TR != null) MGL.tr("glFramebufferTexture2D", target, attachment, textarget, texture, level); // lunar-trace
		flushBatch();
		flushClears();
		int fb = target == 0x8CA8 ? readFb : drawFb;
		Fbo f = fbos.get(fb);
		if (f == null || fb == SCALED_FB) { // render scale: the stand-in keeps its own (smaller) attachments
			return;
		}
		if (attachment >= 0x8CE0 && attachment < 0x8CF0) {
			f.color[attachment - 0x8CE0] = texture;
		} else if (attachment == 0x8D00 || attachment == 0x821A) {
			f.depthTex = texture;
			f.depth = 0;
		}
		if (encFb == drawFb) {
			endEncoders();
		}
	}

	public static int glGenRenderbuffers() {
		if (MGL.TR != null) MGL.tr("glGenRenderbuffers"); // lunar-trace
		return nextRb++;
	}

	public static void glBindRenderbuffer(int target, int rb) {
		if (MGL.TR != null) MGL.tr("glBindRenderbuffer", target, rb); // lunar-trace
		boundRb = rb;
	}

	public static void glDeleteRenderbuffers(int rb) {
		if (MGL.TR != null) MGL.tr("glDeleteRenderbuffers", rb); // lunar-trace
		flushClears();
		Long d = renderbuffers.remove(rb);
		if (d != null) {
			send(d, "release");
		}
	}

	public static void glRenderbufferStorage(int target, int internalformat, int width, int height) {
		if (MGL.TR != null) MGL.tr("glRenderbufferStorage", target, internalformat, width, height); // lunar-trace
		flushBatch();
		if (boundRb == 0) {
			return;
		}
		flushClears();
		Long old = renderbuffers.remove(boundRb);
		if (old != null) {
			send(old, "release");
		}
		renderbuffers.put(boundRb, newTexture(Math.max(1, width), Math.max(1, height), 1, DEPTH32F));
	}

	public static void glFramebufferRenderbuffer(int target, int attachment, int rbTarget, int rb) {
		if (MGL.TR != null) MGL.tr("glFramebufferRenderbuffer", target, attachment, rbTarget, rb); // lunar-trace
		flushClears();
		Fbo f = fbos.get(target == 0x8CA8 ? readFb : drawFb);
		if (f != null && (attachment == 0x8D00 || attachment == 0x821A)) {
			f.depth = rb;
			f.depthTex = 0;
			if (encFb == drawFb) {
				endEncoders();
			}
		}
	}

	public static int glGenFramebuffersEXT() {
		if (MGL.TR != null) MGL.tr("glGenFramebuffersEXT"); // lunar-trace
		return glGenFramebuffers();
	}

	public static void glBindFramebufferEXT(int target, int fb) {
		if (MGL.TR != null) MGL.tr("glBindFramebufferEXT", target, fb); // lunar-trace
		glBindFramebuffer(target, fb);
	}

	public static void glDeleteFramebuffersEXT(int fb) {
		if (MGL.TR != null) MGL.tr("glDeleteFramebuffersEXT", fb); // lunar-trace
		glDeleteFramebuffers(fb);
	}

	public static int glCheckFramebufferStatusEXT(int target) {
		if (MGL.TR != null) MGL.tr("glCheckFramebufferStatusEXT", target); // lunar-trace
		return 0x8CD5;
	}

	public static void glFramebufferTexture2DEXT(int target, int attachment, int textarget, int texture, int level) {
		if (MGL.TR != null) MGL.tr("glFramebufferTexture2DEXT", target, attachment, textarget, texture, level); // lunar-trace
		glFramebufferTexture2D(target, attachment, textarget, texture, level);
	}

	public static int glGenRenderbuffersEXT() {
		if (MGL.TR != null) MGL.tr("glGenRenderbuffersEXT"); // lunar-trace
		return glGenRenderbuffers();
	}

	public static void glBindRenderbufferEXT(int target, int rb) {
		if (MGL.TR != null) MGL.tr("glBindRenderbufferEXT", target, rb); // lunar-trace
		glBindRenderbuffer(target, rb);
	}

	public static void glDeleteRenderbuffersEXT(int rb) {
		if (MGL.TR != null) MGL.tr("glDeleteRenderbuffersEXT", rb); // lunar-trace
		glDeleteRenderbuffers(rb);
	}

	public static void glRenderbufferStorageEXT(int target, int internalformat, int width, int height) {
		if (MGL.TR != null) MGL.tr("glRenderbufferStorageEXT", target, internalformat, width, height); // lunar-trace
		glRenderbufferStorage(target, internalformat, width, height);
	}

	public static void glFramebufferRenderbufferEXT(int target, int attachment, int rbTarget, int rb) {
		if (MGL.TR != null) MGL.tr("glFramebufferRenderbufferEXT", target, attachment, rbTarget, rb); // lunar-trace
		glFramebufferRenderbuffer(target, attachment, rbTarget, rb);
	}

	// Last in the class: static initializers run in order and this one uses the fields above.
	static {
		long dev = Objc.createDevice();
		if (dev == 0L) {
			throw new IllegalStateException("Graft: no Metal device");
		}
		device = dev;
		pool = objc_autoreleasePoolPush();
		poolThread = Thread.currentThread();
		queue = send(device, "newCommandQueue");
		long lib = library();
		fixedLib = lib;
		clearVfn = send(lib, "newFunctionWithName:", nsString("clearvert"));
		vfn = send(lib, "newFunctionWithName:", nsString("vmain"));
		ffn = send(lib, "newFunctionWithName:", nsString("fmain"));
		tvfn = send(lib, "newFunctionWithName:", nsString("tvert"));
		long pd = send(send(cls("MTLRenderPipelineDescriptor"), "alloc"), "init");
		send(pd, "setVertexFunction:", send(lib, "newFunctionWithName:", nsString("bvert")));
		send(pd, "setFragmentFunction:", send(lib, "newFunctionWithName:", nsString("bfrag")));
		send(attachment(pd), "setPixelFormat:", BGRA8);
		presentPipe = newPipeline(pd);
		white = newTexture(1, 1, 1, BGRA8);
		ByteBuffer px = ByteBuffer.allocateDirect(4);
		px.putInt(0, -1);
		upload(white, 0, 0, 0, 1, 1, Objc.address(px), false);
		LOG.info("Graft: Metal renderer active on {}", string(send(device, "name")));
		buildSwap();
	}

	private MGL() {
	}

	// ---------------------------------------------------------------- lunar-trace: frame tracer (diagnostics only)
	// Touch /tmp/graft-trace/request (optionally containing a frame count) to record the GL calls of the next frames into
	// /tmp/graft-trace/trace-<n>.txt; while /tmp/graft-trace/auto exists one frame is recorded every 10 seconds (60 at most).
	static java.io.PrintWriter TR;
	private static int trLeft, trCount, trAuto;
	private static long trNext;

	private static void trFrame() {
		if (TR != null) {
			TR.println("=== present, frame " + frameNumber + " done");
			if (--trLeft <= 0) {
				TR.close();
				TR = null;
			}
			return;
		}
		if ((frameNumber & 15) != 0) {
			return;
		}
		try {
			java.io.File dir = new java.io.File("/tmp/graft-trace"), req = new java.io.File(dir, "request");
			int frames = 0;
			if (req.exists()) {
				frames = 1;
				try {
					frames = Integer.parseInt(new String(java.nio.file.Files.readAllBytes(req.toPath())).trim());
				} catch (Exception ignored) {
				}
				req.delete();
			} else if (trAuto < 60 && System.currentTimeMillis() > trNext && new java.io.File(dir, "auto").exists()) {
				frames = 1;
				trAuto++;
				trNext = System.currentTimeMillis() + 10000L;
			}
			if (frames > 0) {
				trLeft = frames;
				TR = new java.io.PrintWriter(new java.io.BufferedWriter(new java.io.FileWriter(new java.io.File(dir, "trace-" + (trCount++) + ".txt"))));
				TR.println("=== trace at " + new java.util.Date() + ", frame " + frameNumber);
			}
		} catch (Throwable t) {
			TR = null;
		}
	}

	// ---------------------------------------------------------------- lunar-perf: frame-time recorder (diagnostics only)
	// Touch /tmp/graft-trace/frametime (optionally containing a number of seconds, default 30, at most 300) to record every
	// frame for that long into /tmp/graft-trace/frametime-<n>.txt: frame-time percentiles, a histogram, how much of the time
	// went to nextDrawable and waitUntilCompleted, and the worst frames with what happened in them. Idle cost: three
	// System.nanoTime() calls a frame and one File.exists() every 32 frames. Recording allocates nothing per frame; the
	// report is written by a daemon thread.
	private static final int FT_COLS = 8, FT_MAX = 60000;
	// lunar-pace: a second table with each frame's times on the System.nanoTime clock (0 = not known): 0 present start,
	// 1 commit, 2 end, 3 flags (1 shown, 2 no drawable, 4 own present buffer, grid frames per refresh << 8), 4 the display's
	// last refresh, 5-8 the frame's command buffer (kernel start, kernel end, GPU start, GPU end), 9-12 the same for the
	// present buffer when it is separate, 13 time spent in the limiter before the frame, 14 the GPU delay estimate,
	// 15 when the frame's work started. Written next to the report as frametime-<n>.csv.
	private static final int FTX_COLS = 16;
	private static int ftUploads, ftPipes, ftRingAllocs, ftCount, ftFiles, ftFlags;
	private static long ftUploadPx, ftPipeNanos, ftLast, ftEnd, ftDraws, ftGcLast;
	private static long[] ftData, ftX;
	private static java.util.List<java.lang.management.GarbageCollectorMXBean> ftGcBeans;

	private static long ftGc() {
		long n = 0;
		try {
			for (int i = 0; i < ftGcBeans.size(); i++) {
				n += ftGcBeans.get(i).getCollectionCount();
			}
		} catch (Throwable t) {
			return 0;
		}
		return n;
	}

	private static void ftFrame(long t0, long t1, long t2) {
		long now = System.nanoTime();
		long[] d = ftData;
		if (d != null) {
			int o = ftCount * FT_COLS;
			long gc = ftGc();
			d[o] = now - ftLast;
			d[o + 1] = t1 - t0;
			d[o + 2] = now - t2;
			d[o + 3] = drawCalls - ftDraws;
			d[o + 4] = ftUploads;
			d[o + 5] = ftUploadPx;
			d[o + 6] = (long)ftPipes << 40 | Math.min(ftPipeNanos, (1L << 40) - 1);
			d[o + 7] = (gc - ftGcLast) << 8 | Math.min(ftRingAllocs, 255);
			long[] x = ftX; // lunar-pace
			if (x != null) {
				int q = ftCount * FTX_COLS;
				x[q] = t0;
				x[q + 1] = t2;
				x[q + 2] = now;
				x[q + 3] = ftFlags;
				x[q + 4] = paceVsync;
				x[q + 13] = ftSlept;
				x[q + 14] = gpuLat;
				x[q + 15] = gridStart != 0L ? gridStart : paceBegan;
			}
			try {
				if (!Win.isActive()) {
					ftInactive++; // lunar-perf: Lunar caps a background window at about 20 fps; those frames are not stalls
				}
			} catch (Throwable t) {
				// diagnostics only
			}
			ftGcLast = gc;
			if (++ftCount >= FT_MAX || now >= ftEnd) {
				final long[] data = d, xdata = ftX;
				final long period = pacePeriod, boundary = edge();
				final int n = ftCount, file = ftFiles++;
				final String head = "vsync=" + vsync + " drawables=" + drawables() + " target=" + defW + "x" + defH
					+ " pacing=" + (PRESENT_PACING && !vsync) + " shown=" + (ftPresented - ftPresentedStart) + " frames"
					+ " background=" + ftInactive + " frames" // lunar-perf: frames drawn while the window was not in front
					+ " display-locked=" + (paceSync == 1) + " (off the display clock: " + ftUnsynced + " frames, held: " + ftHeld
					+ ", dropped for a newer one: " + ftNewer + ", of those not drawn: " + ftUnseen + " (parts drawn after all: " + ftUnseenSent + ")" + ", refreshes with nothing new: " + ftMissed
					+ ", limiter on the display clock: " + ftLocked + " frames)"
					+ " frame-blend=" + (blendOn && blendFailed == 0) + " (frames mixed into a shown one: " + ftBlended + ")"
					+ " gpu-aware=" + paceGpu + " (GPU delay estimate: " + gpuLat / 1000L + " us)"
					+ " late-draw=" + lateOn + (lateHeavy ? " (too heavy, runs free)" : "") + " frame-grid=" + (gridMode == 0 ? "off" : gridMode == 1 ? "auto" : String.valueOf(gridMode)) + " (frames per refresh now: " + gridK
					+ ", most: " + gridMax + ", shown by " + (gridSlot ? "place" : "hand-over time") + ", frames on the grid: " + ftGrid + ", longer than their step: " + ftGridOver + ", stepped down: " + ftGridDrops
					+ " times, cost of a frame: " + gridCost / 1000L + " us, GPU run: " + gpuRun / 1000L + " us, lead: " + gridLead / 1000L + " us)"
					+ " frames-ahead=" + (frames - 1) + " own-present-buffer=" + paceSplit + " present-sync=" + (vsync || paceDispSync)
					+ " async-present=" + apOn() + " (replaced before the display took them: " + ftReplaced + ")" + " render-priority=" + prioOn
					+ " drawable-first=" + (vsync ? earlyOn : earlyFree) + " edge=" + edge() / 1000L + " vsync-clock=" + (clock() ? gridK > 0 ? "on" : "waiting" : "off")
					+ " start=" + (beat() || freeIs ? beatRefresh == 0L ? "waiting" : freeIs ? "free" : "beat" : "off") + (beatFull ? " fullscreen" : " window") + " aim=" + (freeIs ? beatFull ? freeAim : freeAimWindow : beatFull ? beatAim : beatAimWindow) / 1000L + " spin=" + beatSpin / 1000L
					+ " realtime=" + realtimeIs + " ticks=" + (beatTicks ? tickBase != 0L ? "known" : "unknown" : "off") + " need=" + beatNeed(0, 20) / 1000L + "/" + beatNeed(1, 20) / 1000L
					+ " beat-late=" + ftBeatLate + " beat-drained=" + ftBeatDrained + " per-refresh=" + freeK + " no-drawable=" + ftFreeNone
					+ " tuning=" + paceBoundary / 1000L + "/" + paceHold / 1000L + "/" + (paceNewer ? 1 : 0) + "/" + (paceLock ? 1 : 0) + "/" + paceSafety / 1000L;
				ftData = null;
				ftX = null;
				Thread w = new Thread(() -> ftWrite(data, xdata, n, file, head, period, boundary), "Graft frame-time report"); // a lambda: no new class file
				w.setDaemon(true);
				w.start();
			}
		} else if ((frameNumber & 31) == 0) {
			try {
				// lunar-perf: "<start us> <hold us> [newest 0|1] [lock 0|1] [safety us] [gpu-aware 0|1] [grid 0-8] [frames ahead 1-3]
				// [own present buffer 0|1] [display-synced presents 0|1] [drawables 0|2|3] [most frames per refresh 1-8]
				// [grid budget percent] [shown frame by its place on the grid 0|1] [late drawing 0|1] [its aim us]
				// [drawable first 0|1|2] [its edge us] [vsync by the clock 0|1]", see paceDue, paceLimiter, paceGpu, gridMode, setFrames, paceSplit, paceDispSync
				java.io.File tune = new java.io.File("/tmp/graft-trace/pacing");
				if (tune.exists()) {
					String[] f = new String(java.nio.file.Files.readAllBytes(tune.toPath())).trim().split("\\s+");
					tune.delete();
					paceBoundary = Math.max(-4000, Math.min(4000, Integer.parseInt(f[0]))) * 1000L;
					paceHold = Math.max(0, Math.min(4000, Integer.parseInt(f[1]))) * 1000L;
					if (f.length > 2) {
						paceNewer = !"0".equals(f[2]);
					}
					if (f.length > 3) {
						paceLock = !"0".equals(f[3]);
					}
					if (f.length > 4) {
						paceSafety = Math.max(0, Math.min(4000, Integer.parseInt(f[4]))) * 1000L;
					}
					if (f.length > 5) { // lunar-pace
						paceGpu = !"0".equals(f[5]);
					}
					if (f.length > 6) {
						int m = Math.max(0, Math.min(8, Integer.parseInt(f[6])));
						if (m != gridMode) {
							gridMode = m;
							gridReset();
						}
					}
					if (f.length > 7) {
						setFrames(Integer.parseInt(f[7]) + 1);
					}
					if (f.length > 8) {
						paceSplit = !"0".equals(f[8]);
					}
					if (f.length > 9) {
						paceDispSync = !"0".equals(f[9]);
					}
					if (f.length > 10) {
						paceDrawables = Integer.parseInt(f[10]);
					}
					if (f.length > 9) {
						layerMode();
					}
					if (f.length > 11) {
						int m = Math.max(1, Math.min(8, Integer.parseInt(f[11])));
						if (m != gridMax) {
							gridMax = m;
							gridReset();
						}
					}
					if (f.length > 12) {
						gridBudget = Math.max(50, Math.min(300, Integer.parseInt(f[12])));
					}
					if (f.length > 13) {
						gridSlot = !"0".equals(f[13]);
					}
					if (f.length > 15) { // lunar-late
						lateOn = !"0".equals(f[14]);
						lateAim = Math.max(-4000, Math.min(4000, Integer.parseInt(f[15]))) * 1000L;
						gridReset();
					}
					if (f.length > 16) { // lunar-early
						earlyOn = !"0".equals(f[16]);
						earlyFree = "2".equals(f[16]);
						layerMode();
					}
					if (f.length > 18) { // lunar-clock
						clockOn = !"0".equals(f[18]);
					}
					if (f.length > 17) {
						earlyEdge = Math.max(-6000, Math.min(4000, Integer.parseInt(f[17]))) * 1000L;
						gridReset();
					}
					if (f.length > 23) { // lunar-beat: [frames begun late 0|1] [aim us] [spin us] [real-time 0|1] [ticks foretold 0|1]
						beatConfig(!"0".equals(f[19]));
						beatRefresh = 0L;
						beatAim = beatAimWindow = Math.max(-8000, Math.min(800, Integer.parseInt(f[20]))) * 1000L;
						beatSpin = Math.max(0, Math.min(4000, Integer.parseInt(f[21]))) * 1000L;
						realtimeOn = !"0".equals(f[22]);
						beatTicks = !"0".equals(f[23]);
						freeRealtime = "2".equals(f[22]);
						if (f.length > 24) { // [the same without vsync 0|1]
							freeOn = !"0".equals(f[24]);
							freeAim = freeAimWindow = beatAim;
						}
					}
				}
				java.io.File req = new java.io.File("/tmp/graft-trace/frametime");
				if (req.exists()) {
					int secs = 30;
					try {
						secs = Integer.parseInt(new String(java.nio.file.Files.readAllBytes(req.toPath())).trim());
					} catch (Exception ignored) {
					}
					req.delete();
					if (ftGcBeans == null) {
						ftGcBeans = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans();
					}
					ftGcLast = ftGc();
					ftCount = 0;
					ftPresentedStart = ftPresented; // lunar-perf
					ftInactive = 0; // lunar-perf
					ftBeatLate = ftBeatDrained = ftFreeNone = 0; // lunar-beat
					ftReplaced = ftHeld = ftNewer = ftUnseen = ftUnseenSent = ftMissed = ftUnsynced = ftLocked = ftBlended = ftGrid = ftGridOver = ftGridDrops = 0; // lunar-perf
					ftEnd = now + Math.max(1, Math.min(300, secs)) * 1_000_000_000L;
					ftX = new long[FT_MAX * FTX_COLS]; // lunar-pace
					ftData = new long[FT_MAX * FT_COLS];
				}
			} catch (Throwable t) {
				ftData = null;
			}
		}
		ftLast = now;
		ftDraws = drawCalls;
		ftUploads = ftPipes = ftRingAllocs = 0;
		ftUploadPx = ftPipeNanos = ftSlept = 0L;
	}

	private static String ftPct(long[] v, int n, String unit) {
		if (n == 0) {
			return "no samples";
		}
		long[] a = java.util.Arrays.copyOf(v, n);
		java.util.Arrays.sort(a);
		return String.format("p5 %.2f  p50 %.2f  p95 %.2f  p99 %.2f  max %.2f %s (%d)", a[n / 20] / 1e6, a[n / 2] / 1e6, a[(int)(n * 0.95)] / 1e6,
			a[(int)(n * 0.99)] / 1e6, a[n - 1] / 1e6, unit, n);
	}

	/** lunar-pace: what the display got, from the per-frame times (see FTX_COLS); package-visible for the tests. */
	static String ftPaceReport(long[] d, long[] x, int n, long period, long boundary) {
		StringBuilder b = new StringBuilder("\npacing (shown = handed to the display):\n");
		long[] step = new long[n], lat = new long[n], run = new long[n], queue = new long[n], told = new long[n], olat = new long[n];
		int steps = 0, lats = 0, runs = 0, queues = 0, tolds = 0, olats = 0, uneven = 0, late = 0, lateKnown = 0, ngaps = 0, ahead;
		long lastStart = 0L, lastV = 0L;
		int[] mult = new int[5];
		double sum = 0, sum2 = 0;
		for (int i = 0; i < n; i++) {
			int q = i * FTX_COLS;
			boolean shown = (x[q + 3] & 1L) != 0L, own = (x[q + 3] & 4L) != 0L;
			long commit = x[q + 1], ge = x[q + (own ? 12 : 8)], v = x[q + 4];
			if (v != 0L && v != lastV) {
				if (lastV != 0L && v > lastV) {
					ngaps++;
					mult[(int)Math.min(4L, Math.max(0L, ((v - lastV) * 2L + period / 2L) / period - 1L))]++; // in half refresh intervals: 0.5, 1, 1.5, 2, more
				}
				lastV = v;
			}
			if (x[q + 8] != 0L && x[q + 7] != 0L) {
				run[runs++] = x[q + 8] - x[q + 7];
				queue[queues++] = x[q + 7] - commit;
				if (!shown || own) {
					olat[olats++] = x[q + 8] - commit;
				}
			}
			if (!shown) {
				continue;
			}
			if (lastStart != 0L && x[q + 15] != 0L) {
				long s = x[q + 15] - lastStart;
				step[steps++] = s;
				sum += s / 1e6;
				sum2 += s / 1e6 * (s / 1e6);
				if (Math.abs(s - period) > 1000000L) {
					uneven++;
				}
			}
			lastStart = x[q + 15];
			if (ge != 0L) {
				lat[lats++] = ge - commit;
				if (v != 0L) {
					lateKnown++;
					if (Math.floorDiv(ge - v - boundary, period) > Math.floorDiv(commit - v - boundary, period)) {
						late++; // the GPU finished it in a later refresh interval than the one it was handed over in
					}
				}
			}
		}
		// How long after the GPU finished a frame the render thread was told (only frames it actually waited for). The
		// frame waited for is 1 to 3 frames back; the distance is found from the data.
		for (ahead = 1; ahead <= 3; ahead++) {
			int hit = 0, tried = 0;
			for (int i = ahead; i < n && tried < 200; i++) {
				long ge = x[(i - ahead) * FTX_COLS + 8], end = x[i * FTX_COLS + 2];
				if (ge != 0L && d[i * FT_COLS + 2] > 100000L) {
					tried++;
					if (end >= ge && end - ge < d[i * FT_COLS + 2] + 200000L) {
						hit++;
					}
				}
			}
			if (tried > 0 && hit * 2 > tried) {
				break;
			}
		}
		if (ahead <= 3) {
			for (int i = ahead; i < n; i++) {
				long ge = x[(i - ahead) * FTX_COLS + 8], end = x[i * FTX_COLS + 2];
				if (ge != 0L && d[i * FT_COLS + 2] > 100000L && end >= ge) {
					told[tolds++] = end - ge;
				}
			}
		}
		double mean = steps == 0 ? 0 : sum / steps, sd = steps == 0 ? 0 : Math.sqrt(Math.max(0, sum2 / steps - mean * mean));
		b.append("step between the game times of consecutive shown frames: ").append(ftPct(step, steps, "ms"))
			.append(String.format("; standard deviation %.2f ms; more than 1 ms off the refresh interval (%.2f ms): %d of %d%n", sd, period / 1e6, uneven, steps));
		b.append("shown frames, hand-over to GPU finished: ").append(ftPct(lat, lats, "ms"))
			.append(String.format("; finished in a later refresh interval than handed over: %d of %d%n", late, lateKnown));
		b.append("other frames, hand-over to GPU finished: ").append(ftPct(olat, olats, "ms")).append('\n');
		b.append("every frame, hand-over to GPU start: ").append(ftPct(queue, queues, "ms")).append('\n');
		b.append("every frame, GPU run time: ").append(ftPct(run, runs, "ms")).append('\n');
		b.append("GPU finished to render thread told (frames it waited for): ").append(ftPct(told, tolds, "ms")).append('\n');
		b.append(String.format("display refresh times seen: %d; spacing in refresh intervals: half %d, one %d, one and a half %d, two %d, more %d%n", ngaps + 1, mult[0], mult[1],
			mult[2], mult[3], mult[4]));
		return b.toString();
	}

	/** Report text for n recorded frames (FT_COLS longs each); package-visible for the tests. */
	static String ftReport(long[] d, int n, String head) {
		StringBuilder b = new StringBuilder();
		if (n <= 0) {
			return "no frames\n";
		}
		long[] iv = new long[n];
		long total = 0, nd = 0, wc = 0, gcs = 0;
		int nd1 = 0, nd4 = 0, wc1 = 0, up = 0;
		long upIv = 0;
		for (int i = 0; i < n; i++) {
			int o = i * FT_COLS;
			iv[i] = d[o] = Math.max(1L, Math.min(d[o], 1L << 46)); // bounded (about 19 hours): the sort key below shifts it by 16
			total += d[o];
			nd += d[o + 1];
			wc += d[o + 2];
			gcs += d[o + 7] >> 8;
			if (d[o + 1] > 1_000_000L) nd1++;
			if (d[o + 1] > 4_000_000L) nd4++;
			if (d[o + 2] > 1_000_000L) wc1++;
			if (d[o + 4] > 0) {
				up++;
				upIv += d[o];
			}
		}
		long[] sorted = iv.clone();
		java.util.Arrays.sort(sorted);
		int slow = Math.max(1, n / 100), slow01 = Math.max(1, n / 1000);
		long slowSum = 0, slowSum01 = 0;
		for (int i = 0; i < slow; i++) {
			slowSum += sorted[n - 1 - i];
			if (i < slow01) slowSum01 += sorted[n - 1 - i];
		}
		b.append("Graft frame times: ").append(n).append(" frames in ").append(ftMs(total / 1000)).append(" s, ").append(head).append('\n');
		b.append(String.format("average %.1f fps (%.2f ms)   1%% low %.1f fps (%.2f ms)   0.1%% low %.1f fps (%.2f ms)%n", n * 1e9 / total, total / 1e6 / n,
			slow * 1e9 / slowSum, slowSum / 1e6 / slow, slow01 * 1e9 / slowSum01, slowSum01 / 1e6 / slow01));
		b.append(String.format("frame time ms: min %.2f  p50 %.2f  p90 %.2f  p95 %.2f  p99 %.2f  p99.9 %.2f  max %.2f%n", sorted[0] / 1e6, sorted[n / 2] / 1e6,
			sorted[(int)(n * 0.90)] / 1e6, sorted[(int)(n * 0.95)] / 1e6, sorted[(int)(n * 0.99)] / 1e6, sorted[Math.min(n - 1, (int)(n * 0.999))] / 1e6, sorted[n - 1] / 1e6));
		b.append(String.format("nextDrawable: %.1f%% of the time, over 1 ms in %d frames, over 4 ms in %d frames%n", nd * 100.0 / total, nd1, nd4));
		b.append(String.format("wait for the previous frame's GPU work + frame reset: %.1f%% of the time, over 1 ms in %d frames%n", wc * 100.0 / total, wc1));
		b.append(String.format("frames with texture uploads (game ticks, UI): %d, average %.2f ms; other frames average %.2f ms%n", up, up == 0 ? 0 : upIv / 1e6 / up,
			n == up ? 0 : (total - upIv) / 1e6 / (n - up)));
		b.append("garbage collections during the recording: ").append(gcs).append("\n\nhistogram (frame time, ms):\n");
		double[] edges = {2, 4, 6, 7, 8, 9, 10, 12, 14, 17, 20, 25, 33, 50, 100, 250, 1e9};
		int[] hist = new int[edges.length];
		for (int i = 0; i < n; i++) {
			int k = 0;
			while (k < edges.length - 1 && iv[i] / 1e6 >= edges[k]) k++;
			hist[k]++;
		}
		for (int k = 0; k < edges.length; k++) {
			b.append(String.format("%8s - %-6s %7d  %5.1f%%%n", k == 0 ? "0" : ftNum(edges[k - 1]), k == edges.length - 1 ? "" : ftNum(edges[k]), hist[k], hist[k] * 100.0 / n));
		}
		b.append("\nworst frames (at = seconds into the recording; next = nextDrawable; wait = GPU wait; pipes = pipeline states built):\n");
		b.append("      at    frame ms    next ms   wait ms   draws  uploads  upload px  pipes  pipe ms  rings  gc\n");
		long[] idx = new long[n], at = new long[n]; // idx: frame time << 16 | frame index (n <= FT_MAX < 65536), sorted
		long acc = 0;
		for (int i = 0; i < n; i++) {
			idx[i] = iv[i] << 16 | i;
			at[i] = acc;
			acc += iv[i];
		}
		java.util.Arrays.sort(idx);
		for (int k = 0; k < Math.min(n, 60); k++) {
			int i = (int)(idx[n - 1 - k] & 0xFFFF), o = i * FT_COLS;
			b.append(String.format("%8.2f  %10.2f  %9.2f  %8.2f  %6d  %7d  %9d  %5d  %7.2f  %5d  %2d%n", at[i] / 1e9, d[o] / 1e6, d[o + 1] / 1e6, d[o + 2] / 1e6, d[o + 3],
				d[o + 4], d[o + 5], d[o + 6] >>> 40, (d[o + 6] & (1L << 40) - 1) / 1e6, d[o + 7] & 255, d[o + 7] >> 8));
		}
		return b.toString();
	}

	private static String ftNum(double v) {
		return String.valueOf((int)v);
	}

	private static String ftMs(long micros) {
		return String.format("%.1f", micros / 1e6);
	}

	/**
	 * lunar-pace: what was really on screen, from the display's report for each presented drawable (on[i]: nanoseconds,
	 * -1 never shown, 0 no report). The game-time steps above say how even the frames were made; this says how even they
	 * were shown. Package-visible for the tests.
	 */
	static String ftScreenReport(long[] x, long[] on, int n, long period) {
		StringBuilder b = new StringBuilder("\non screen (the display's report for each frame handed to it):\n");
		long[] lat = new long[n], gap = new long[n];
		int lats = 0, gaps = 0, handed = 0, never = 0, silent = 0, judder = 0, compared = 0;
		int[] mult = new int[6];
		long lastOn = 0L, lastGame = 0L;
		for (int i = 0; i < n; i++) {
			int q = i * FTX_COLS;
			if ((x[q + 3] & 1L) == 0L) {
				continue;
			}
			handed++;
			if (on[i] == 0L) {
				silent++;
				continue;
			}
			if (on[i] < 0L) {
				never++;
				continue;
			}
			lat[lats++] = on[i] - x[q + 1];
			long game = x[q + 15];
			if (lastOn != 0L) {
				long s = on[i] - lastOn;
				gap[gaps++] = s;
				mult[(int)Math.min(5L, Math.max(0L, (s + period / 2L) / period))]++;
				if (game != 0L && lastGame != 0L) {
					compared++;
					if (Math.abs(s - (game - lastGame)) > period / 2L) {
						judder++; // shown a refresh earlier or later than its place in game time
					}
				}
			}
			lastOn = on[i];
			lastGame = game;
		}
		b.append(String.format("handed over: %d, appeared: %d, never shown (replaced before a refresh): %d, no report: %d%n", handed, lats, never, silent));
		b.append("hand-over to on screen: ").append(ftPct(lat, lats, "ms")).append('\n');
		b.append("time on screen between consecutive frames: ").append(ftPct(gap, gaps, "ms")).append('\n');
		b.append(String.format("the same in refresh intervals (%.2f ms): same refresh %d, one %d, two %d, three %d, four %d, more %d%n", period / 1e6, mult[0], mult[1], mult[2],
			mult[3], mult[4], mult[5]));
		b.append(String.format("shown at least half a refresh away from its game-time step: %d of %d%n", judder, compared));
		return b.toString();
	}

	private static void ftWrite(long[] d, long[] x, int n, int file, String head, long period, long boundary) {
		long[] on = null; // lunar-pace: on-screen times, see Pt
		if (x != null) {
			try {
				Thread.sleep(300L); // the last frames' reports
				long[] pairs = new long[2 * 16384];
				int got = Pt.read(pairs);
				if (got > 0) {
					on = new long[n];
					for (int i = 0; i < got; i++) {
						long tag = pairs[2 * i];
						int row = (int)tag;
						if (tag >>> 32 == file && row >= 0 && row < n) {
							on[row] = pairs[2 * i + 1];
						}
					}
				}
			} catch (Throwable t) {
				on = null;
			}
		}
		try (java.io.FileWriter w = new java.io.FileWriter(new java.io.File("/tmp/graft-trace", "frametime-" + file + ".txt"))) {
			String report;
			try {
				report = ftReport(d, n, head);
				if (x != null) { // lunar-pace
					int at = report.indexOf("\nhistogram");
					String pace = ftPaceReport(d, x, n, period, boundary);
					if (on != null) {
						pace += ftScreenReport(x, on, n, period);
					}
					report = at < 0 ? report + pace : report.substring(0, at) + pace + report.substring(at);
				}
			} catch (Throwable t) {
				report = "report failed: " + t + "\n";
			}
			w.write("recorded until " + new java.util.Date() + "\n" + report);
		} catch (Throwable t) {
			LOG.warn("Graft: frame-time report failed: {}", t.toString());
		}
		if (x == null) {
			return;
		}
		try (java.io.PrintWriter w = new java.io.PrintWriter(new java.io.BufferedWriter(new java.io.FileWriter(new java.io.File("/tmp/graft-trace", "frametime-" + file + ".csv"))))) {
			// lunar-pace: every frame, times in microseconds from the first frame's present start (empty = not known)
			w.println("frame,interval,next,wait,draws,uploads,start,commit,end,flags,refresh,kstart,kend,gstart,gend,pkstart,pkend,pgstart,pgend,slept,delay,began,onscreen");
			long t0 = x[0];
			StringBuilder b = new StringBuilder();
			for (int i = 0; i < n; i++) {
				int o = i * FT_COLS, q = i * FTX_COLS;
				b.setLength(0);
				b.append(i).append(',').append(d[o] / 1000L).append(',').append(d[o + 1] / 1000L).append(',').append(d[o + 2] / 1000L).append(',').append(d[o + 3]).append(',').append(d[o + 4]);
				for (int c = 0; c < FTX_COLS; c++) {
					long v = x[q + c];
					b.append(',');
					if (c == 3) {
						b.append(v);
					} else if (c == 13 || c == 14) {
						b.append(v / 1000L);
					} else if (v != 0L) {
						b.append((v - t0) / 1000L);
					}
				}
				b.append(',');
				if (on != null && on[i] != 0L) {
					b.append(on[i] < 0L ? -1L : (on[i] - t0) / 1000L);
				}
				w.println(b);
			}
		} catch (Throwable t) {
			LOG.warn("Graft: frame-time table failed: {}", t.toString());
		}
	}

	static void tr(String name, Object... args) {
		StringBuilder b = new StringBuilder(rec != null ? "[L" + recId + "] " : "").append(name).append('(');
		for (int i = 0; i < args.length; i++) {
			Object a = args[i];
			if (i > 0) {
				b.append(", ");
			}
			if (a instanceof Buffer) {
				Buffer u = (Buffer)a;
				b.append(a.getClass().getSimpleName().replace("Direct", "").replace("U", "")).append('[').append(u.position()).append('+').append(u.remaining()).append(']');
				if (a instanceof FloatBuffer && u.remaining() <= 16) {
					FloatBuffer f = (FloatBuffer)a;
					for (int k = f.position(); k < f.limit(); k++) {
						b.append(k == f.position() ? '{' : ' ').append(f.get(k));
					}
					b.append('}');
				}
			} else if (a instanceof int[]) {
				b.append(java.util.Arrays.toString((int[])a));
			} else if (a instanceof float[]) {
				b.append(java.util.Arrays.toString((float[])a));
			} else if (a instanceof Integer && ((Integer)a > 255 || (Integer)a < -255)) {
				b.append("0x").append(Integer.toHexString((Integer)a)).append('=').append(a);
			} else if (a instanceof CharSequence && ((CharSequence)a).length() > 60) {
				b.append('"').append(((CharSequence)a).subSequence(0, 60).toString().replace('\n', ' ')).append("...\"");
			} else {
				b.append(a);
			}
		}
		b.append(')');
		StackTraceElement[] stack = new Throwable().getStackTrace();
		for (int i = 0, shown = 0; i < stack.length && shown < 6; i++) {
			String c = stack[i].getClassName();
			if (c.startsWith("dev.graft.legacy.MGL") || c.startsWith("dev.graft.legacy.Programs")) {
				continue;
			}
			b.append(shown++ == 0 ? "    @ " : " < ").append(c.substring(c.lastIndexOf('.') + 1)).append('.').append(stack[i].getMethodName());
		}
		TR.println(b);
	}

	private static void trDraw(int mode, int count) {
		Tex t = textures.get(bound[0]);
		float[] m = mvStack[mvTop], p = prStack[prTop];
		TR.println("    DRAW mode=" + mode + " n=" + count + " fb=" + drawFb + " prog=" + (Programs.current != null ? Programs.current.id : 0)
			+ " tex2d=" + st.tex2d[0] + "/" + st.tex2d[1] + " bound0=" + bound[0] + (t == null ? "(none)" : "(" + t.w + "x" + t.h + " fmt" + t.format + (t.mtl == 0L ? " NO-STORAGE" : "") + ")")
			+ " bound1=" + bound[1] + " unit=" + unit + " fmt=" + java.util.Arrays.toString(dFmt).replace(", 0", ",")
			+ " color=" + java.util.Arrays.toString(color) + " blend=" + st.blend + "(" + Integer.toHexString(st.srcRgb) + "," + Integer.toHexString(st.dstRgb) + ")"
			+ " alpha=" + st.alphaTest + "(" + Integer.toHexString(st.alphaFunc) + "," + st.alphaRef + ") depth=" + st.depthTest + " light=" + st.lighting + " fog=" + st.fog
			+ " env0=" + Integer.toHexString(st.env[0]) + " vp=" + vx + "," + vy + "," + vw + "," + vh + " scis=" + st.scissorTest
			+ " mv=[" + m[0] + "," + m[5] + "," + m[12] + "," + m[13] + "," + m[14] + "] pr=[" + p[0] + "," + p[5] + "," + p[10] + "," + p[11] + "]");
	}
}
