package dev.graft.legacy;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * Exercises the lunar-compat additions of the patched MGL / Programs / Mice against the mock Objc (no libgraft, no Metal).
 * Checks Java-side logic only: state bookkeeping, byte packing, buffer copy-on-write. Not a test of Metal behaviour.
 */
public final class LunarCompatTest {
	private static int checks, failures;

	private static void check(boolean ok, String what) {
		checks++;
		if (!ok) {
			failures++;
			System.out.println("FAIL: " + what);
		}
	}

	private static void eq(long got, long want, String what) {
		check(got == want, what + " (got " + got + " / 0x" + Long.toHexString(got) + ", want " + want + ")");
	}

	private static void eqf(float got, float want, String what) {
		check(got == want, what + " (got " + got + ", want " + want + ")");
	}

	private static ByteBuffer direct(int n) {
		return ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
	}

	private static final int TEXTURE_2D = 0xDE1, BLEND = 0xBE2, ALPHA_TEST = 0xBC0, DEPTH_TEST = 0xB71, CULL_FACE = 0xB44, LIGHTING = 0xB50,
		FOG = 0xB60, SCISSOR_TEST = 0xC11, POLYGON_OFFSET_FILL = 0x8037, COLOR_MATERIAL = 0xB57, LIGHT0 = 0x4000, LIGHT1 = 0x4001,
		RESCALE_NORMAL = 0x803A, NORMALIZE = 0xBA1, DITHER = 0xBD0;

	private static void isEnabled() {
		int[] caps = {TEXTURE_2D, BLEND, ALPHA_TEST, DEPTH_TEST, CULL_FACE, LIGHTING, FOG, SCISSOR_TEST, POLYGON_OFFSET_FILL, COLOR_MATERIAL,
			LIGHT0, LIGHT1, RESCALE_NORMAL, NORMALIZE};
		for (int cap : caps) {
			check(!MGL.glIsEnabled(cap), "cap 0x" + Integer.toHexString(cap) + " starts disabled");
		}
		check(MGL.glIsEnabled(DITHER), "GL_DITHER starts enabled");
		for (int cap : caps) {
			MGL.glEnable(cap);
			check(MGL.glIsEnabled(cap), "cap 0x" + Integer.toHexString(cap) + " enabled");
			for (int other : caps) {
				if (other != cap) {
					check(!MGL.glIsEnabled(other), "cap 0x" + Integer.toHexString(other) + " untouched by 0x" + Integer.toHexString(cap));
				}
			}
			MGL.glDisable(cap);
			check(!MGL.glIsEnabled(cap), "cap 0x" + Integer.toHexString(cap) + " disabled again");
		}
		// the save/restore pattern from the task statement, with the state on
		MGL.glEnable(TEXTURE_2D);
		MGL.glEnable(BLEND);
		boolean t = MGL.glIsEnabled(TEXTURE_2D), b = MGL.glIsEnabled(BLEND), a = MGL.glIsEnabled(ALPHA_TEST);
		MGL.glDisable(TEXTURE_2D);
		MGL.glDisable(BLEND);
		MGL.glEnable(ALPHA_TEST);
		if (t) MGL.glEnable(TEXTURE_2D); else MGL.glDisable(TEXTURE_2D);
		if (b) MGL.glEnable(BLEND); else MGL.glDisable(BLEND);
		if (a) MGL.glEnable(ALPHA_TEST); else MGL.glDisable(ALPHA_TEST);
		check(MGL.glIsEnabled(TEXTURE_2D) && MGL.glIsEnabled(BLEND) && !MGL.glIsEnabled(ALPHA_TEST), "save/restore round trip");
		// per-unit GL_TEXTURE_2D
		MGL.glActiveTexture(0x84C1);
		check(!MGL.glIsEnabled(TEXTURE_2D), "unit 1 texture off while unit 0 is on");
		MGL.glEnable(TEXTURE_2D);
		MGL.glActiveTexture(0x84C0);
		MGL.glDisable(TEXTURE_2D);
		check(!MGL.glIsEnabled(TEXTURE_2D), "unit 0 texture off");
		MGL.glActiveTexture(0x84C1);
		check(MGL.glIsEnabled(TEXTURE_2D), "unit 1 texture still on");
		MGL.glDisable(TEXTURE_2D);
		MGL.glActiveTexture(0x84C0);
		// glPushAttrib / glPopAttrib
		MGL.glEnable(COLOR_MATERIAL);
		MGL.glPushAttrib(0xFFFFF);
		MGL.glDisable(COLOR_MATERIAL);
		MGL.glDisable(BLEND);
		MGL.glEnable(FOG);
		MGL.glEnable(NORMALIZE);
		check(!MGL.glIsEnabled(COLOR_MATERIAL) && !MGL.glIsEnabled(BLEND) && MGL.glIsEnabled(FOG) && MGL.glIsEnabled(NORMALIZE), "inside push");
		MGL.glPopAttrib();
		check(MGL.glIsEnabled(COLOR_MATERIAL) && MGL.glIsEnabled(BLEND) && !MGL.glIsEnabled(FOG) && !MGL.glIsEnabled(NORMALIZE), "after pop");
		// display list: compiled, not executed
		int list = MGL.glGenLists(1);
		MGL.glNewList(list, 0x1300);
		MGL.glEnable(FOG);
		MGL.glEnable(RESCALE_NORMAL);
		check(!MGL.glIsEnabled(FOG) && !MGL.glIsEnabled(RESCALE_NORMAL), "glEnable while compiling a list is not applied");
		MGL.glEndList();
		MGL.glCallList(list);
		check(MGL.glIsEnabled(FOG) && MGL.glIsEnabled(RESCALE_NORMAL), "glCallList applies it");
		MGL.glDisable(FOG);
		MGL.glDisable(RESCALE_NORMAL);
		MGL.glDisable(BLEND);
		MGL.glDisable(COLOR_MATERIAL);
		// many untracked caps (array growth)
		for (int c = 0x9000; c < 0x9020; c++) {
			MGL.glEnable(c);
		}
		boolean all = true;
		for (int c = 0x9000; c < 0x9020; c++) {
			all &= MGL.glIsEnabled(c);
		}
		check(all && MGL.glIsEnabled(DITHER), "32 untracked caps remembered");
		for (int c = 0x9000; c < 0x9020; c += 2) {
			MGL.glDisable(c);
		}
		all = true;
		for (int c = 0x9000; c < 0x9020; c++) {
			all &= MGL.glIsEnabled(c) == ((c & 1) == 1);
		}
		check(all, "every other untracked cap disabled");
	}

	private static void getters() {
		eq(MGL.glGetInteger(0xBC1), 0x207, "GL_ALPHA_TEST_FUNC default GL_ALWAYS");
		MGL.glAlphaFunc(0x204, 0.1f);
		eq(MGL.glGetInteger(0xBC1), 0x204, "GL_ALPHA_TEST_FUNC");
		eqf(MGL.glGetFloat(0xBC2), 0.1f, "GL_ALPHA_TEST_REF");
		FloatBuffer fb = direct(64).asFloatBuffer();
		fb.position(2);
		MGL.glGetFloat(0xBC2, fb);
		eqf(fb.get(2), 0.1f, "GL_ALPHA_TEST_REF into a buffer at its position");
		eq(fb.position(), 2, "position unchanged");
		eq(MGL.glGetInteger(0x821B), 2, "GL_MAJOR_VERSION");
		eq(MGL.glGetInteger(0x821C), 1, "GL_MINOR_VERSION");
		eq(MGL.glGetInteger(0x85B5), 0, "GL_VERTEX_ARRAY_BINDING");
		IntBuffer ib = direct(64).asIntBuffer();
		MGL.glGetInteger(0x821B, ib);
		eq(ib.get(0), 2, "GL_MAJOR_VERSION into a buffer");
		MGL.glBlendFunc(0x302, 0x303);
		eq(MGL.glGetInteger(0xBE1), 0x302, "GL_BLEND_SRC");
		eq(MGL.glGetInteger(0xBE0), 0x303, "GL_BLEND_DST");
		MGL.glBlendFuncSeparate(0x302, 0x303, 1, 0);
		eq(MGL.glGetInteger(0x80C9), 0x302, "GL_BLEND_SRC_RGB");
		eq(MGL.glGetInteger(0x80C8), 0x303, "GL_BLEND_DST_RGB");
		eq(MGL.glGetInteger(0x80CB), 1, "GL_BLEND_SRC_ALPHA");
		eq(MGL.glGetInteger(0x80CA), 0, "GL_BLEND_DST_ALPHA");
		eq(MGL.glGetInteger(0x8009), 0x8006, "GL_BLEND_EQUATION");
		MGL.glDepthFunc(0x203);
		eq(MGL.glGetInteger(0xB74), 0x203, "GL_DEPTH_FUNC");
		MGL.glDepthMask(false);
		eq(MGL.glGetInteger(0xB72), 0, "GL_DEPTH_WRITEMASK");
		MGL.glDepthMask(true);
		eq(MGL.glGetInteger(0xB72), 1, "GL_DEPTH_WRITEMASK");
		MGL.glActiveTexture(0x84C1);
		eq(MGL.glGetInteger(0x84E0), 0x84C1, "GL_ACTIVE_TEXTURE");
		MGL.glBindTexture(TEXTURE_2D, 77);
		eq(MGL.glGetInteger(0x8069), 77, "GL_TEXTURE_BINDING_2D unit 1");
		MGL.glActiveTexture(0x84C0);
		eq(MGL.glGetInteger(0x8069), 0, "GL_TEXTURE_BINDING_2D unit 0");
		MGL.glMatrixMode(0x1701);
		eq(MGL.glGetInteger(0xBA0), 0x1701, "GL_MATRIX_MODE");
		MGL.glMatrixMode(0x1700);
		eq(MGL.glGetInteger(0xB54), 0x1D01, "GL_SHADE_MODEL default");
		MGL.glShadeModel(0x1D00);
		eq(MGL.glGetInteger(0xB54), 0x1D00, "GL_SHADE_MODEL");
		MGL.glShadeModel(0x1D01);
		eq(MGL.glGetInteger(0x8B8D), 0, "GL_CURRENT_PROGRAM");
		MGL.glViewport(1, 2, 30, 40);
		MGL.glGetInteger(0xBA2, ib);
		check(ib.get(0) == 1 && ib.get(1) == 2 && ib.get(2) == 30 && ib.get(3) == 40, "GL_VIEWPORT");
		MGL.glScissor(5, 6, 7, 8);
		MGL.glGetInteger(0xC10, ib);
		check(ib.get(0) == 5 && ib.get(1) == 6 && ib.get(2) == 7 && ib.get(3) == 8, "GL_SCISSOR_BOX");
		MGL.glViewport(0, 0, 64, 48);
		// colours
		MGL.glColor4d(0.25, 0.5, 0.75, 1.0);
		MGL.glGetFloat(0xB00, fb);
		check(fb.get(2) == 0.25f && fb.get(3) == 0.5f && fb.get(4) == 0.75f && fb.get(5) == 1f, "glColor4d -> GL_CURRENT_COLOR");
		eqf(MGL.glGetFloat(0xB00), 0.25f, "glGetFloat(GL_CURRENT_COLOR) first component");
		MGL.glColor3d(1.0, 0.0, 0.5);
		MGL.glGetFloat(0xB00, fb);
		check(fb.get(2) == 1f && fb.get(3) == 0f && fb.get(4) == 0.5f && fb.get(5) == 1f, "glColor3d");
		MGL.glColor4ub((byte)255, (byte)0, (byte)51, (byte)102);
		MGL.glGetFloat(0xB00, fb);
		check(fb.get(2) == 1f && fb.get(3) == 0f && fb.get(4) == 0.2f && fb.get(5) == 0.4f, "glColor4ub");
		MGL.glColor4f(1, 1, 1, 1);
		MGL.glPolygonOffset(-3f, -3.5f);
		eqf(MGL.glGetFloat(0x8038), -3f, "GL_POLYGON_OFFSET_FACTOR");
		eqf(MGL.glGetFloat(0x2A00), -3.5f, "GL_POLYGON_OFFSET_UNITS");
	}

	private static Objc.MBuf mbuf(long handle) {
		return Objc.bufs.get(handle);
	}

	/** Handle of the MTLBuffer the last draw bound at vertex-buffer index 1 (the position array). */
	private static long lastPositionBuffer() {
		long h = 0;
		for (long[] e : Objc.vbufLog) {
			if (e[0] != -1 && e[2] == 1) {
				h = e[0];
			}
		}
		return h;
	}

	private static byte peek(long handle, int at) {
		return Objc.view(mbuf(handle).addr, mbuf(handle).len).get(at);
	}

	private static ByteBuffer quad(float x) {
		ByteBuffer b = direct(4 * 24);
		for (int i = 0; i < 4; i++) {
			b.putFloat(x + (i & 1)).putFloat(i >> 1).putFloat(0f).putFloat(0f).putFloat(0f).putInt(-1);
		}
		b.flip();
		return b;
	}

	private static final int[] QUAD_FMT = {30, 9, 29, 0, 0}, QUAD_OFF = {0, 20, 12, 0, 0};

	private static void quads(float x) {
		MGL.submit(7, 4, 24, QUAD_FMT, QUAD_OFF, Objc.address(quad(x)));
	}

	/** The block of parts bound last (vertex buffer 20), or null. */
	private static ByteBuffer lastParts() {
		ByteBuffer b = null;
		for (long[] e : Objc.vbufLog) {
			if (e[0] != -1 && e[2] == 20) {
				b = Objc.view(mbuf(e[0]).addr, mbuf(e[0]).len);
				b.position((int)e[1]);
				b = b.slice().order(java.nio.ByteOrder.nativeOrder());
			}
		}
		return b;
	}

	private static boolean partsReady() {
		Objc.vbufLog.clear();
		for (int i = 0; i < 1000 && lastParts() == null; i++) {
			quads(0);
			MGL.flushBatch();
			try {
				Thread.sleep(5);
			} catch (InterruptedException e) {
				return false;
			}
		}
		return lastParts() != null;
	}

	/** lunar-cpu: quads join the draw before when, and only when, nothing on the encoder has to change in between. */
	private static void joining() {
		MGL.flushBatch();
		check(partsReady(), "the pipeline with vpart gets built");
		int d = Objc.draws;
		quads(0);
		MGL.glPushMatrix();
		MGL.glTranslatef(1, 2, 3);
		MGL.glPopMatrix();
		boolean blend = MGL.glIsEnabled(BLEND);
		MGL.glEnable(BLEND);
		MGL.glDisable(BLEND);
		if (blend) {
			MGL.glEnable(BLEND);
		}
		MGL.glColor4f(0.5f, 1, 1, 1); // these vertices have their own color
		quads(1);
		MGL.flushBatch();
		eq(Objc.draws, d + 1, "state set and set back in between: one draw");
		// another matrix, or another current value the vertices do not have: a part of its own in the same draw
		Objc.vbufLog.clear();
		MGL.glLoadIdentity();
		quads(2);
		quads(2);
		MGL.glTranslatef(1, 0, 0);
		quads(3);
		MGL.flushBatch();
		eq(Objc.draws, d + 2, "another matrix: one draw");
		ByteBuffer part = lastParts();
		check(part.getShort(0) == 0 && part.getShort(2) == 0 && part.getShort(4) == 1, "the part of each quad");
		check(part.getFloat(1024 + 64 + 48) == 0f && part.getFloat(1024 + 176 + 64 + 48) == 1f, "each part has its matrix");
		quads(2);
		MGL.glEnable(0xB50);
		quads(3);
		MGL.flushBatch();
		eq(Objc.draws, d + 4, "lighting switched on: two draws");
		MGL.glDisable(0xB50);
		// a small vertex buffer draw joins too, and later changes of the buffer do not reach it
		int vbo = MGL.glGenBuffers();
		MGL.glBindBuffer(0x8892, vbo);
		MGL.glBufferData(0x8892, quad(4), 0x88E4);
		MGL.glVertexPointer(3, 0x1406, 24, 0L);
		MGL.glTexCoordPointer(2, 0x1406, 24, 12L);
		MGL.glColorPointer(4, 0x1401, 24, 20L);
		MGL.glEnableClientState(0x8074);
		MGL.glEnableClientState(0x8078);
		MGL.glEnableClientState(0x8076);
		quads(5);
		int bufs = Objc.bufs.size();
		MGL.glDrawArrays(7, 0, 4);
		MGL.glBufferSubData(0x8892, 0L, quad(9));
		MGL.glDrawArrays(7, 0, 4);
		MGL.flushBatch();
		eq(Objc.draws, d + 5, "submit and two buffer draws in one");
		eq(Objc.bufs.size(), bufs, "no copy of the buffer for the update between them");
		MGL.glDisableClientState(0x8078);
		MGL.glDisableClientState(0x8076);
		MGL.glDisableClientState(0x8074);
		MGL.glBindBuffer(0x8892, 0);
		MGL.glDeleteBuffers(vbo);
		MGL.glColor4f(1, 1, 1, 1);
		MGL.glLoadIdentity();
	}

	private static void buffers() {
		MGL.copyMax = 0; // draws that read the buffer object itself (as larger draws do)
		int vbo = MGL.glGenBuffers(), ebo = MGL.glGenBuffers();
		eq(MGL.glGetInteger(0x8894), 0, "GL_ARRAY_BUFFER_BINDING starts 0");
		MGL.glBindBuffer(0x8892, vbo);
		MGL.glBindBuffer(0x8893, ebo);
		eq(MGL.glGetInteger(0x8894), vbo, "GL_ARRAY_BUFFER_BINDING");
		eq(MGL.glGetInteger(0x8895), ebo, "GL_ELEMENT_ARRAY_BUFFER_BINDING");
		int before = Objc.bufs.size();
		MGL.glBufferData(0x8892, 36L, 0x88E8); // 3 vertices of 3 floats, no data
		eq(Objc.bufs.size(), before + 1, "glBufferData(size) allocates one buffer");
		// fill through glBufferSubData: FloatBuffer with a non-zero position, then a ByteBuffer
		FloatBuffer f = direct(64).asFloatBuffer();
		f.put(99f).put(new float[] {0, 0, 0, 1, 0, 0}).flip();
		f.position(1);
		MGL.glBufferSubData(0x8892, 0L, f);
		ByteBuffer b = direct(12);
		b.putFloat(0f).putFloat(1f).putFloat(0f).flip();
		MGL.glBufferSubData(0x8892, 24L, b);
		eq(Objc.bufs.size(), before + 1, "glBufferSubData before any draw writes in place");
		MGL.glEnableClientState(0x8074);
		MGL.glVertexPointer(3, 0x1406, 0, 0L);
		Objc.vbufLog.clear();
		int d0 = Objc.draws;
		MGL.glDrawArrays(4, 0, 3);
		eq(Objc.draws, d0 + 1, "one draw encoded");
		long h1 = lastPositionBuffer();
		check(h1 != 0 && mbuf(h1) != null && mbuf(h1).len == 36, "the draw reads the 36-byte buffer");
		FloatBuffer got = Objc.view(mbuf(h1).addr, 36).asFloatBuffer();
		float[] want = {0, 0, 0, 1, 0, 0, 0, 1, 0};
		boolean same = true;
		for (int i = 0; i < 9; i++) {
			same &= got.get(i) == want[i];
		}
		check(same, "buffer contents after glBufferData(size) + 2x glBufferSubData");
		// update after the draw: copy-on-write
		ByteBuffer upd = direct(4);
		upd.putFloat(5f).flip();
		MGL.glBufferSubData(0x8892, 12L, upd);
		eqf(Objc.view(mbuf(h1).addr, 36).asFloatBuffer().get(3), 1f, "the buffer the earlier draw reads keeps its contents");
		check(mbuf(h1).released, "old buffer released (the command buffer holds it)");
		Objc.vbufLog.clear();
		MGL.glDrawArrays(4, 0, 3);
		long h2 = lastPositionBuffer();
		check(h2 != 0 && h2 != h1, "the next draw reads a new buffer");
		FloatBuffer got2 = Objc.view(mbuf(h2).addr, 36).asFloatBuffer();
		check(got2.get(3) == 5f && got2.get(0) == 0f && got2.get(7) == 1f, "new buffer = old contents + the update");
		// out of range and unbound: ignored
		int n = Objc.bufs.size();
		MGL.glBufferSubData(0x8892, 34L, upd);
		MGL.glBufferSubData(0x8892, -4L, upd);
		MGL.glBindBuffer(0x8892, 0);
		MGL.glBufferSubData(0x8892, 0L, upd);
		MGL.glBufferData(0x8892, 16L, 0x88E4);
		eq(Objc.bufs.size(), n, "out-of-range / unbound calls allocate nothing");
		eqf(Objc.view(mbuf(h2).addr, 36).asFloatBuffer().get(8), 0f, "out-of-range update not written");
		// glBufferData(ByteBuffer) (the pre-existing overload) still replaces the storage
		MGL.glBindBuffer(0x8892, vbo);
		ByteBuffer whole = direct(24);
		for (int i = 0; i < 6; i++) {
			whole.putFloat(i + 10);
		}
		whole.flip();
		MGL.glBufferData(0x8892, whole, 0x88E4);
		Objc.vbufLog.clear();
		MGL.glDrawArrays(4, 0, 2);
		long h3 = lastPositionBuffer();
		check(h3 != h2 && mbuf(h3).len == 24 && Objc.view(mbuf(h3).addr, 24).asFloatBuffer().get(5) == 15f, "glBufferData(ByteBuffer) path");
		check(mbuf(h2).released, "replaced buffer released");
		// streaming: an update of bytes no draw has read goes in place; one that overlaps a drawn range copies
		int stream = MGL.glGenBuffers();
		MGL.glBindBuffer(0x8892, stream);
		MGL.glBufferData(0x8892, 72L, 0x88E0);
		FloatBuffer tri = direct(36).asFloatBuffer();
		tri.put(new float[] {1, 2, 3, 4, 5, 6, 7, 8, 9}).flip();
		MGL.glBufferSubData(0x8892, 0L, tri);
		MGL.glVertexPointer(3, 0x1406, 0, 0L);
		Objc.vbufLog.clear();
		MGL.glDrawArrays(4, 0, 3);
		long s1 = lastPositionBuffer();
		int count = Objc.bufs.size();
		tri.put(0, 11f);
		MGL.glBufferSubData(0x8892, 36L, tri);
		eq(Objc.bufs.size(), count, "append after a draw writes in place");
		Objc.vbufLog.clear();
		MGL.glDrawArrays(4, 3, 3);
		check((lastPositionBuffer() == s1 || lastPositionBuffer() == 0) && Objc.view(mbuf(s1).addr, 72).asFloatBuffer().get(9) == 11f, "second draw reads the same buffer"); // (0: still bound, reached by the first vertex number)
		tri.put(0, 21f);
		MGL.glBufferSubData(0x8892, 60L, (FloatBuffer)tri.duplicate().limit(3)); // overlaps the second draw's bytes 36..72
		eq(Objc.bufs.size(), count + 1, "overlapping update copies");
		check(Objc.view(mbuf(s1).addr, 72).asFloatBuffer().get(15) == 7f && mbuf(s1).released, "drawn buffer keeps its bytes");
		Objc.vbufLog.clear();
		MGL.glDrawArrays(4, 0, 6);
		long s2 = lastPositionBuffer();
		FloatBuffer all = Objc.view(mbuf(s2).addr, 72).asFloatBuffer();
		check(s2 != s1 && all.get(0) == 1f && all.get(9) == 11f && all.get(15) == 21f && all.get(17) == 3f, "copy = old bytes + update");
		MGL.glBindBuffer(0x8892, vbo);
		MGL.glVertexPointer(3, 0x1406, 0, 0L);
		// element buffer storage
		MGL.glBufferData(0x8893, 8L, 0x88E4);
		ByteBuffer idx = direct(4);
		idx.putShort((short)1).putShort((short)2).flip();
		MGL.glBufferSubData(0x8893, 4L, idx);
		MGL.glBindBuffer(0x8892, 0);
		MGL.glBindBuffer(0x8893, 0);
		MGL.glDisableClientState(0x8074);
	}

	private static Objc.MTex boundTex(int id) throws Exception {
		java.lang.reflect.Field tf = MGL.class.getDeclaredField("textures");
		tf.setAccessible(true);
		Object t = ((MGL.IntMap<?>)tf.get(null)).get(id);
		java.lang.reflect.Field mf = t.getClass().getDeclaredField("mtl");
		mf.setAccessible(true);
		return Objc.texs.get(mf.getLong(t));
	}

	private static void redTextures() throws Exception {
		// 5x3 GL_RED / GL_R8, default GL_UNPACK_ALIGNMENT 4: rows of 8 bytes
		int tex = MGL.glGenTextures();
		MGL.glBindTexture(TEXTURE_2D, tex);
		ByteBuffer padded = direct(8 * 2 + 5);
		for (int row = 0; row < 3; row++) {
			for (int col = 0; col < 5; col++) {
				padded.put(row * 8 + col, (byte)(row * 16 + col + 1));
			}
			for (int col = 5; col < 8 && row < 2; col++) {
				padded.put(row * 8 + col, (byte)0xEE); // padding must not show up
			}
		}
		MGL.glTexImage2D(TEXTURE_2D, 0, 0x1903, 5, 3, 0, 0x1903, 0x1401, padded);
		Objc.MTex m = boundTex(tex);
		check(m != null && m.fmt == 10 && m.w == 5 && m.h == 3, "GL_RED internal format -> R8Unorm texture");
		boolean ok = true;
		for (int row = 0; row < 3; row++) {
			for (int col = 0; col < 5; col++) {
				ok &= m.data[row * 5 + col] == (byte)(row * 16 + col + 1);
			}
		}
		check(ok, "GL_RED upload with 4-byte row alignment");
		// tight rows after glPixelStorei(GL_UNPACK_ALIGNMENT, 1); sub-rectangle at (1, 1)
		MGL.glPixelStorei(0xCF5, 1);
		ByteBuffer tight = direct(6);
		for (int i = 0; i < 6; i++) {
			tight.put(i, (byte)(0x70 + i));
		}
		MGL.glTexSubImage2D(TEXTURE_2D, 0, 1, 1, 3, 2, 0x1903, 0x1401, tight);
		check(m.data[1 * 5 + 1] == 0x70 && m.data[1 * 5 + 3] == 0x72 && m.data[2 * 5 + 1] == 0x73 && m.data[2 * 5 + 3] == 0x75
			&& m.data[1 * 5] == 17 && m.data[1 * 5 + 4] == 21 && m.data[0] == 1, "GL_RED sub-image, alignment 1");
		// GL_UNPACK_ROW_LENGTH / SKIP: a 2x2 window out of a 4-wide image
		MGL.glPixelStorei(0xCF2, 4);
		MGL.glPixelStorei(0xCF4, 1);
		MGL.glPixelStorei(0xCF3, 1);
		ByteBuffer big = direct(16);
		for (int i = 0; i < 16; i++) {
			big.put(i, (byte)(0x40 + i));
		}
		MGL.glTexSubImage2D(TEXTURE_2D, 0, 0, 0, 2, 2, 0x1903, 0x1401, big);
		check(m.data[0] == 0x45 && m.data[1] == 0x46 && m.data[5] == 0x49 && m.data[6] == 0x4A, "GL_RED with row length and skips");
		MGL.glPixelStorei(0xCF2, 0);
		MGL.glPixelStorei(0xCF4, 0);
		MGL.glPixelStorei(0xCF3, 0);
		// outside the texture: dropped, nothing written
		MGL.glTexSubImage2D(TEXTURE_2D, 0, 4, 2, 3, 2, 0x1903, 0x1401, tight);
		check(m.data[2 * 5 + 4] == (byte)(2 * 16 + 5), "GL_RED upload outside the texture is dropped");
		// GL_R8 sized internal format
		int tex2 = MGL.glGenTextures();
		MGL.glBindTexture(TEXTURE_2D, tex2);
		MGL.glTexImage2D(TEXTURE_2D, 0, 0x8229, 2, 1, 0, 0x1903, 0x1401, (ByteBuffer)direct(2).put((byte)9).put((byte)8).flip());
		Objc.MTex m2 = boundTex(tex2);
		check(m2.fmt == 10 && m2.data[0] == 9 && m2.data[1] == 8, "GL_R8 internal format");
		// GL_RED bytes into an RGBA texture: (r, 0, 0, 1), stored BGRA
		int tex3 = MGL.glGenTextures();
		MGL.glBindTexture(TEXTURE_2D, tex3);
		MGL.glTexImage2D(TEXTURE_2D, 0, 0x1908, 2, 1, 0, 0x1903, 0x1401, (ByteBuffer)direct(2).put((byte)0x33).put((byte)0x44).flip());
		Objc.MTex m3 = boundTex(tex3);
		check(m3.fmt == 80 && m3.data[0] == 0 && m3.data[1] == 0 && m3.data[2] == 0x33 && m3.data[3] == -1 && m3.data[6] == 0x44 && m3.data[7] == -1,
			"GL_RED into an RGBA texture");
		MGL.glPixelStorei(0xCF5, 4);
		MGL.glBindTexture(TEXTURE_2D, 0);
	}

	private static void pixelStore() throws Exception {
		eq(MGL.glGetInteger(0xCF5), 4, "GL_UNPACK_ALIGNMENT default");
		eq(MGL.glGetInteger(0xD05), 4, "GL_PACK_ALIGNMENT default");
		eq(MGL.glGetInteger(0xCF2) | MGL.glGetInteger(0xCF3) | MGL.glGetInteger(0xCF4), 0, "row length / skips default 0");
		MGL.glPixelStorei(0xCF5, 1);
		MGL.glPixelStorei(0xCF2, 7);
		MGL.glPixelStorei(0xCF4, 2);
		MGL.glPixelStorei(0xCF3, 3);
		MGL.glPixelStorei(0xD05, 8);
		check(MGL.glGetInteger(0xCF5) == 1 && MGL.glGetInteger(0xCF2) == 7 && MGL.glGetInteger(0xCF4) == 2 && MGL.glGetInteger(0xCF3) == 3
			&& MGL.glGetInteger(0xD05) == 8, "glPixelStorei values read back");
		MGL.glPixelStorei(0xCF5, 0);
		MGL.glPixelStorei(0xCF5, 3);
		MGL.glPixelStorei(0xCF2, -1);
		MGL.glPixelStorei(0xD05, 16);
		check(MGL.glGetInteger(0xCF5) == 1 && MGL.glGetInteger(0xCF2) == 7 && MGL.glGetInteger(0xD05) == 8, "invalid glPixelStorei values ignored");
		// the save / set / upload / restore sequence of a dirty-rectangle texture driver
		int tex = MGL.glGenTextures();
		MGL.glBindTexture(TEXTURE_2D, 0);
		MGL.glPixelStorei(0xCF5, 4);
		MGL.glPixelStorei(0xCF2, 0);
		MGL.glPixelStorei(0xCF4, 0);
		MGL.glPixelStorei(0xCF3, 0);
		MGL.glPixelStorei(0xD05, 4);
		int sTex = MGL.glGetInteger(0x8069), sRows = MGL.glGetInteger(0xCF3), sPix = MGL.glGetInteger(0xCF4), sLen = MGL.glGetInteger(0xCF2),
			sAlign = MGL.glGetInteger(0xCF5);
		MGL.glBindTexture(TEXTURE_2D, tex);
		MGL.glTexImage2D(TEXTURE_2D, 0, 0x8058, 6, 5, 0, 0x1908, 0x1401, (ByteBuffer)null);
		Objc.MTex m = boundTex(tex);
		check(m != null && m.fmt == 80 && m.w == 6 && m.h == 5, "glTexImage2D(GL_RGBA8, null) allocates a BGRA8 texture");
		// an 8x7 BGRA bitmap; pixel (bx, by) = bytes (by*16+bx, 0x40|.., 0x80|.., 0xC0|..); upload its rect (3,2) 4x3 to (1,1)
		ByteBuffer bmp = direct(8 * 7 * 4);
		for (int i = 0; i < 56; i++) {
			int v = (i / 8) * 16 + i % 8;
			bmp.put((byte)v).put((byte)(0x40 | v)).put((byte)(0x80 | v)).put((byte)(0xC0 | v));
		}
		bmp.flip();
		MGL.glPixelStorei(0xCF3, 2);
		MGL.glPixelStorei(0xCF4, 3);
		MGL.glPixelStorei(0xCF2, 8);
		MGL.glPixelStorei(0xCF5, 4);
		MGL.glTexSubImage2D(TEXTURE_2D, 0, 1, 1, 4, 3, 0x80E1, 0x1401, bmp);
		boolean ok = true;
		for (int row = 0; row < 3; row++) {
			for (int col = 0; col < 4; col++) {
				int v = (row + 2) * 16 + col + 3, at = ((row + 1) * 6 + col + 1) * 4;
				ok &= m.data[at] == (byte)v && m.data[at + 1] == (byte)(0x40 | v) && m.data[at + 2] == (byte)(0x80 | v) && m.data[at + 3] == (byte)(0xC0 | v);
			}
		}
		check(ok && m.data[0] == 0 && m.data[(1 * 6 + 5) * 4] == 0 && m.data[(4 * 6 + 1) * 4] == 0, "BGRA dirty rectangle (row length 8, skips 3/2)");
		// same rectangle as RGBA through the IntBuffer overload, at (0, 2): stored BGRA, so bytes 0 and 2 swap
		MGL.glTexSubImage2D(TEXTURE_2D, 0, 0, 2, 4, 3, 0x1908, 0x1401, bmp.asIntBuffer());
		ok = true;
		for (int row = 0; row < 3; row++) {
			for (int col = 0; col < 4; col++) {
				int v = (row + 2) * 16 + col + 3, at = ((row + 2) * 6 + col) * 4;
				ok &= m.data[at + 2] == (byte)v && m.data[at + 1] == (byte)(0x40 | v) && m.data[at] == (byte)(0x80 | v) && m.data[at + 3] == (byte)(0xC0 | v);
			}
		}
		check(ok, "RGBA dirty rectangle through glTexSubImage2D(IntBuffer)");
		// the rectangle ending at the bitmap's last pixel: nothing past it may be read (the bitmap is exactly 8x7)
		MGL.glPixelStorei(0xCF3, 5);
		MGL.glPixelStorei(0xCF4, 6);
		MGL.glTexSubImage2D(TEXTURE_2D, 0, 4, 0, 2, 2, 0x80E1, 0x1401, bmp);
		check(m.data[4 * 4] == (byte)(5 * 16 + 6) && m.data[(6 + 5) * 4] == (byte)(6 * 16 + 7), "rectangle at the end of the bitmap");
		// outside the texture: dropped
		MGL.glTexSubImage2D(TEXTURE_2D, 0, 5, 4, 2, 2, 0x80E1, 0x1401, bmp);
		check(m.data[(4 * 6 + 5) * 4] == 0, "dirty rectangle outside the texture is dropped");
		// skips only (row length 0): a 6-wide source, 2 rows down
		MGL.glPixelStorei(0xCF2, 0);
		MGL.glPixelStorei(0xCF4, 0);
		MGL.glPixelStorei(0xCF3, 2);
		ByteBuffer six = direct(6 * 3 * 4);
		for (int i = 0; i < 72; i++) {
			six.put(i, (byte)(i + 1));
		}
		MGL.glTexSubImage2D(TEXTURE_2D, 0, 0, 0, 6, 1, 0x80E1, 0x1401, six);
		check(m.data[0] == 49 && m.data[23] == 72, "skip rows without a row length");
		// restore, as the driver does, and a plain full upload afterwards behaves as before
		MGL.glPixelStorei(0xCF3, sRows);
		MGL.glPixelStorei(0xCF4, sPix);
		MGL.glPixelStorei(0xCF2, sLen);
		MGL.glPixelStorei(0xCF5, sAlign);
		check(MGL.glGetInteger(0xCF5) == 4 && MGL.glGetInteger(0xCF2) == 0 && MGL.glGetInteger(0xCF3) == 0 && MGL.glGetInteger(0xCF4) == 0, "restored");
		ByteBuffer full = direct(6 * 5 * 4);
		for (int i = 0; i < 120; i++) {
			full.put(i, (byte)(i + 100));
		}
		MGL.glTexSubImage2D(TEXTURE_2D, 0, 0, 0, 6, 5, 0x80E1, 0x1401, full);
		ok = true;
		for (int i = 0; i < 120; i++) {
			ok &= m.data[i] == (byte)(i + 100);
		}
		check(ok, "plain BGRA upload unchanged");
		// GL_RGB: tight rows on the plain path (as before, alignment not applied), row length honoured otherwise
		ByteBuffer rgb = direct(3 * 2 * 3);
		for (int i = 0; i < 18; i++) {
			rgb.put(i, (byte)(i + 1));
		}
		MGL.glTexSubImage2D(TEXTURE_2D, 0, 0, 0, 3, 2, 0x1907, 0x1401, rgb);
		check(m.data[0] == 3 && m.data[1] == 2 && m.data[2] == 1 && m.data[3] == -1 && m.data[6 * 4] == 12 && m.data[6 * 4 + 2] == 10
			&& m.data[(6 + 2) * 4 + 2] == 16, "plain GL_RGB upload (3x2, tight rows)");
		MGL.glPixelStorei(0xCF2, 3);
		MGL.glPixelStorei(0xCF4, 1);
		MGL.glPixelStorei(0xCF5, 1);
		MGL.glTexSubImage2D(TEXTURE_2D, 0, 0, 3, 2, 2, 0x1907, 0x1401, rgb);
		check(m.data[3 * 6 * 4 + 2] == 4 && m.data[(3 * 6 + 1) * 4 + 2] == 7 && m.data[4 * 6 * 4 + 2] == 13 && m.data[(4 * 6 + 1) * 4] == 18,
			"GL_RGB with row length 3 and skip pixels 1");
		MGL.glPixelStorei(0xCF2, 0);
		MGL.glPixelStorei(0xCF4, 0);
		MGL.glPixelStorei(0xCF5, 4);
		MGL.glBindTexture(TEXTURE_2D, sTex);
		eq(MGL.glGetInteger(0x8069), 0, "texture binding restored");
	}

	private static void readPixels() {
		// a 3x2 RGBA texture as the read framebuffer's color attachment; pixel (x, y) = (16y+x+1, 0x80+.., 0x40+.., 0xC0+..)
		int tex = MGL.glGenTextures();
		MGL.glBindTexture(TEXTURE_2D, tex);
		ByteBuffer src = direct(24);
		for (int i = 0; i < 6; i++) {
			int v = (i / 3) * 16 + i % 3 + 1;
			src.put((byte)v).put((byte)(0x80 + v)).put((byte)(0x40 + v)).put((byte)(0xC0 + v));
		}
		src.flip();
		MGL.glTexImage2D(TEXTURE_2D, 0, 0x1908, 3, 2, 0, 0x1908, 0x1401, src);
		int fbo = MGL.glGenFramebuffers();
		MGL.glBindFramebuffer(0x8D40, fbo);
		MGL.glFramebufferTexture2D(0x8D40, 0x8CE0, TEXTURE_2D, tex, 0);
		ByteBuffer out = direct(64);
		out.position(4);
		MGL.glReadPixels(0, 0, 3, 2, 0x1908, 0x1401, out);
		eq(out.position(), 4, "glReadPixels leaves the position");
		boolean ok = true;
		for (int i = 0; i < 24; i++) {
			ok &= out.get(4 + i) == src.get(i);
		}
		check(ok && out.get(3) == 0 && out.get(28) == 0, "GL_RGBA / GL_UNSIGNED_BYTE");
		out = direct(64);
		MGL.glReadPixels(0, 0, 3, 2, 0x80E1, 0x1401, out);
		check(out.get(0) == src.get(2) && out.get(1) == src.get(1) && out.get(2) == src.get(0) && out.get(3) == src.get(3)
			&& out.get(20) == src.get(22), "GL_BGRA / GL_UNSIGNED_BYTE");
		// GL_RGB, default GL_PACK_ALIGNMENT 4: 9-byte rows padded to 12
		out = direct(64);
		for (int i = 0; i < 64; i++) {
			out.put(i, (byte)0x5A);
		}
		MGL.glReadPixels(0, 0, 3, 2, 0x1907, 0x1401, out);
		ok = true;
		for (int row = 0; row < 2; row++) {
			for (int col = 0; col < 3; col++) {
				for (int c = 0; c < 3; c++) {
					ok &= out.get(row * 12 + col * 3 + c) == src.get((row * 3 + col) * 4 + c);
				}
			}
		}
		check(ok && out.get(9) == 0x5A && out.get(11) == 0x5A && out.get(21) == 0x5A, "GL_RGB with 4-byte row alignment (padding untouched)");
		MGL.glPixelStorei(0xD05, 1);
		out = direct(64);
		MGL.glReadPixels(0, 0, 3, 2, 0x1907, 0x1401, out);
		check(out.get(9) == src.get(12) && out.get(17) == src.get(22) && out.get(18) == 0, "GL_RGB with GL_PACK_ALIGNMENT 1");
		// partly outside the attachment: x from -1, y from 1, 3x3 -> only (0..1, 1) exists
		out = direct(64);
		for (int i = 0; i < 64; i++) {
			out.put(i, (byte)0x5A);
		}
		MGL.glReadPixels(-1, 1, 3, 3, 0x1908, 0x1401, out);
		ok = out.get(0) == 0x5A && out.get(3) == 0x5A; // column x=-1
		for (int i = 0; i < 8; i++) {
			ok &= out.get(4 + i) == src.get(12 + i); // row y=1, x=0..1
		}
		for (int i = 12; i < 36; i++) {
			ok &= out.get(i) == 0x5A; // rows y=2,3
		}
		check(ok, "rectangle clipped to the attachment");
		// sub-rectangle
		out = direct(16);
		MGL.glReadPixels(1, 1, 2, 1, 0x1908, 0x1401, out);
		check(out.get(0) == src.get(16) && out.get(7) == src.get(23), "sub-rectangle");
		// too small / unsupported: untouched
		out = direct(8);
		MGL.glReadPixels(0, 0, 3, 2, 0x1908, 0x1401, out);
		MGL.glReadPixels(0, 0, 1, 1, 0x1908, 0x1406, out);
		check(out.get(0) == 0 && out.get(7) == 0, "too-small buffer and unsupported type leave the buffer alone");
		MGL.glPixelStorei(0xD05, 4);
		MGL.glBindFramebuffer(0x8D40, 0);
		MGL.glBindTexture(TEXTURE_2D, 0);
		// the window framebuffer: 64x48 BGRA8, a read at its far corner works and one fully outside is a no-op
		out = direct(16);
		MGL.glReadPixels(63, 47, 2, 2, 0x1908, 0x1401, out);
		MGL.glReadPixels(100, 100, 1, 1, 0x1908, 0x1401, out);
		check(true, "window framebuffer reads did not throw");
	}

	private static void programsAndMouse() {
		int sh = Programs.glCreateShader(0x8B31), pr = Programs.glCreateProgram();
		IntBuffer ib = direct(16).asIntBuffer();
		ib.position(1);
		Programs.glGetShader(sh, 0x8B81, ib);
		eq(ib.get(1), Programs.glGetShaderi(sh, 0x8B81), "glGetShader(IntBuffer) = glGetShaderi");
		eq(ib.get(1), 1, "COMPILE_STATUS");
		Programs.glGetProgram(pr, 0x8B82, ib);
		eq(ib.get(1), Programs.glGetProgrami(pr, 0x8B82), "glGetProgram(IntBuffer) = glGetProgrami");
		eq(Programs.glGetProgram(pr, 0x8B82), 0, "LINK_STATUS of an unlinked program");
		eq(Programs.glGetShader(sh, 0x8B4F), 0x8B31, "shader OBJECT_TYPE");
		eq(ib.position(), 1, "position unchanged");
		check(Mice.hasWheel(), "Mouse.hasWheel");
		Win.created = true;
		Mice.setGrabbed(true);
		eq(Objc.cursorHooks, 1, "cursor hook tried at the first grab");
		Mice.setGrabbed(false);
		Mice.setGrabbed(true);
		Mice.setGrabbed(false);
		eq(Objc.cursorHooks, 2, "cursor hook tried until Lunar's library is there, not after");
		Win.created = false;
	}

	private static java.lang.reflect.Field field(String name) throws Exception {
		java.lang.reflect.Field f = MGL.class.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	/** Values of the logged calls of this selector, in order; only from the given thread (null = any). */
	private static java.util.List<Long> logged(String selector, String thread) {
		java.util.List<Long> out = new java.util.ArrayList<Long>();
		synchronized (Objc.presentLog) {
			for (String line : Objc.presentLog) {
				String who = line.substring(line.indexOf(' ') + 1, line.lastIndexOf(' '));
				if (line.startsWith(selector + ' ') && (thread == null || thread.equals(who))) {
					out.add(Long.parseLong(line.substring(line.lastIndexOf(' ') + 1)));
				}
			}
		}
		return out;
	}

	private static void waitFor(java.util.function.BooleanSupplier done) throws Exception {
		long end = System.nanoTime() + 2000000000L;
		while (!done.getAsBoolean() && System.nanoTime() < end) {
			Thread.sleep(1);
		}
	}

	/** lunar-async: the render thread never waits for a drawable, the newest frame is shown, no frame twice or out of order. */
	private static void asyncPresent() throws Exception {
		final String render = Thread.currentThread().getName(), own = "Graft present";
		MGL.earlyOn = false; // see drawableFirst
		MGL.setVSync(false);
		MGL.setLayer(0x99990L);
		for (int mode = 0; mode < 2; mode++) {
			MGL.blendOn = mode == 1;
			Objc.presentLog.clear();
			Objc.drawableGate = new java.util.concurrent.CountDownLatch(1); // the display holds every drawable
			MGL.ftReplaced = 0;
			long from = System.nanoTime();
			while (logged("encodeSignalEvent:value:", null).size() < 5 && System.nanoTime() - from < 2000000000L) {
				MGL.present();
				Thread.sleep(2);
			}
			java.util.List<Long> made = logged("encodeSignalEvent:value:", render);
			check(made.size() == 5 && MGL.ftReplaced == 4, "blocked display: the game goes on, older frames are replaced, blend " + mode + " (" + made.size() + ", " + MGL.ftReplaced + ")");
			waitFor(() -> logged("nextDrawable", own).size() == 1);
			check(logged("nextDrawable", own).size() == 1 && logged("nextDrawable", render).isEmpty() && logged("presentDrawable:", null).isEmpty(),
				"only the present thread waits for a drawable");
			Objc.drawableGate.countDown();
			Objc.drawableGate = null;
			waitFor(() -> logged("presentDrawable:", own).size() == 1);
			Thread.sleep(20);
			eq(logged("presentDrawable:", own).size(), 1, "one present once a drawable is free");
			eq(logged("encodeWaitForEvent:value:", own).get(0), made.get(4), "it is the newest frame, after its GPU work");
			for (int i = 0; i < 60; i++) {
				MGL.present();
				Thread.sleep(2);
			}
			waitFor(() -> logged("presentDrawable:", own).size() + MGL.ftReplaced == logged("encodeSignalEvent:value:", render).size());
			java.util.List<Long> shown = logged("encodeWaitForEvent:value:", own);
			made = logged("encodeSignalEvent:value:", render);
			boolean rising = true;
			for (int i = 1; i < shown.size(); i++) {
				rising &= shown.get(i) > shown.get(i - 1);
			}
			check(rising && shown.size() >= 4 && shown.size() + MGL.ftReplaced == made.size(), "every frame shown once, in order (" + shown.size() + " of " + made.size() + ")");
			check(logged("nextDrawable", render).isEmpty() && logged("presentDrawable:", render).isEmpty(), "no present on the render thread");
		}
		// a slot that waits to be shown or is being read is never handed out for drawing
		waitFor(() -> MGL.apReady < 0 && MGL.apReading < 0);
		for (int r = -1; r < 3; r++) {
			for (int g = -1; g < 3; g++) {
				MGL.apReading = g; // before apReady: the present thread is asleep until notified
				MGL.apReady = r;
				int f = MGL.apFree();
				check(f != r && f != g, "free slot " + f + " with ready " + r + ", read " + g);
			}
		}
		MGL.apReady = MGL.apReading = -1;
		// another window size: new textures, still shown
		Win.width = 80;
		Objc.presentLog.clear();
		for (int i = 0; i < 30; i++) {
			MGL.present();
			Thread.sleep(2);
		}
		waitFor(() -> !logged("presentDrawable:", own).isEmpty());
		boolean size = true;
		for (long t : (long[])field("apTex").get(null)) {
			size &= t == 0L || Objc.texs.get(t).w == 80;
		}
		check(size && !logged("presentDrawable:", own).isEmpty() && !MGL.apFailed, "resize");
		// no drawable (window not on screen): the frame stays ready and is shown later
		Objc.noDrawable = true;
		Objc.presentLog.clear();
		while (logged("encodeSignalEvent:value:", null).isEmpty()) {
			MGL.present();
			Thread.sleep(2);
		}
		waitFor(() -> logged("nextDrawable", own).size() > 2);
		check(logged("presentDrawable:", null).isEmpty() && MGL.apReady >= 0, "no drawable, nothing presented, frame kept");
		Objc.noDrawable = false;
		waitFor(() -> logged("presentDrawable:", own).size() == 1);
		eq(logged("presentDrawable:", own).size(), 1, "shown when a drawable comes");
		// off: as before, on the render thread
		MGL.paceAsync = false;
		Thread.sleep(20);
		Objc.presentLog.clear();
		for (int i = 0; i < 30; i++) {
			MGL.present();
			Thread.sleep(2);
		}
		check(logged("presentDrawable:", render).size() >= 2 && logged("nextDrawable", own).isEmpty() && logged("encodeSignalEvent:value:", null).isEmpty(),
			"asyncPresent=false presents on the render thread");
		MGL.paceAsync = true;
		MGL.blendOn = false;
		Win.width = 64;
		MGL.setVSync(true);
		Objc.presentLog.clear();
		MGL.present();
		check(logged("presentDrawable:", render).size() == 1, "vsync presents on the render thread");
		drawableFirst(render, own);
		vsyncClock();
		vsyncBeat();
		onDisplay();
	}

	/** lunar-early: every frame's drawable is there before the frame is begun, on both ways of presenting. */
	private static void drawableFirst(String render, String own) throws Exception {
		MGL.earlyOn = MGL.earlyFree = true;
		MGL.present(); // takes the first one ahead
		Objc.presentLog.clear();
		for (int i = 0; i < 5; i++) {
			MGL.present();
		}
		String order = "";
		synchronized (Objc.presentLog) {
			for (String line : Objc.presentLog) {
				order += line.startsWith("nextDrawable") ? "n" : line.startsWith("presentDrawable:") ? "p" : "";
			}
		}
		check(order.equals("pnpnpnpnpn"), "vsync: present, then the next drawable (" + order + ")");
		Win.width = 80; // the one in hand has the old size
		Objc.presentLog.clear();
		MGL.present();
		check(logged("nextDrawable", render).size() == 2 && logged("presentDrawable:", render).size() == 1, "vsync: another drawable after a resize");
		Objc.noDrawable = true;
		MGL.present(); // shows the one in hand, gets none
		Objc.presentLog.clear();
		MGL.present();
		check(logged("nextDrawable", render).size() == 1 && logged("presentDrawable:", render).isEmpty(), "vsync: not on screen, asked once a frame");
		Objc.noDrawable = false;
		MGL.present();
		// vsync off: the render thread gives its drawable back, the present thread takes one ahead
		MGL.setVSync(false);
		Objc.presentLog.clear();
		for (int i = 0; i < 40; i++) {
			MGL.present();
			Thread.sleep(2);
		}
		final java.lang.reflect.Field held = field("apHeld");
		check(field("ndHeld").getLong(null) == 0L && logged("nextDrawable", render).isEmpty(), "vsync off: none on the render thread");
		waitFor(() -> {
			try {
				return MGL.apReady < 0 && held.getLong(null) != 0L;
			} catch (IllegalAccessException e) {
				return false;
			}
		});
		int taken = logged("nextDrawable", own).size(), shown = logged("presentDrawable:", own).size();
		check(shown >= 4 && taken - shown <= 1 && taken >= shown && held.getLong(null) != 0L, "vsync off: one drawable ahead (" + taken + ", " + shown + ")");
		Win.width = 64;
		MGL.present(); // a resize while the present thread holds one must not block
		check(!MGL.apFailed, "resize while a drawable is held");
		MGL.setVSync(true);
		waitFor(() -> {
			try {
				return held.getLong(null) == 0L;
			} catch (IllegalAccessException e) {
				return false;
			}
		});
		eq(held.getLong(null), 0L, "vsync on: the present thread gives its drawable back");
		MGL.earlyOn = MGL.earlyFree = false;
		MGL.present();
	}

	/** lunar-clock: one frame for each place (70 and every 100 from it), whichever of them is given. */
	private static void vsyncClock() {
		long p = 100000000L;
		for (long base : new long[] {70, 170, 1070}) {
			long b = base * p / 100;
			eq(MGL.clockStart(70 * p / 100, p, b, p), 170 * p / 100, "the next place");
			eq(MGL.clockStart(71 * p / 100, p, b, p), 170 * p / 100, "after a start a little late too");
			eq(MGL.clockStart(170 * p / 100, 175 * p / 100, b, p), 270 * p / 100, "none is used twice");
			eq(MGL.clockStart(70 * p / 100, 170 * p / 100 + 900000L, b, p), 170 * p / 100, "a little late: at once");
			eq(MGL.clockStart(70 * p / 100, 200 * p / 100, b, p), 270 * p / 100, "a long frame: the next place that is left");
			eq(MGL.clockStart(70 * p / 100, 445 * p / 100, b, p), 470 * p / 100, "and after a hitch");
		}
	}

	/** lunar-beat and lunar-free against a display (Sim): 0.4 ms of work a frame, 1.5 ms in one of 20 a second. */
	private static void onDisplay() throws Exception {
		field("paceScreen").setLong(null, 0L);
		field("presentInterval").setLong(null, 0L);
		field("paceKeyTs").setLong(null, 0L);
		MGL.earlyOn = MGL.beatOn = MGL.freeOn = MGL.paceAsync = true;
		MGL.lateOn = MGL.blendOn = false;
		MGL.gridMode = 1;
		MGL.gridMax = 8;
		String render = Thread.currentThread().getName();
		for (int run = 0; run < 4; run++) {
			boolean sync = run == 0;
			MGL.blendOn = run >= 2;
			field("paceSync").setInt(null, 0);
			field("presentInterval").setLong(null, 0L);
			field("paceVsync").setLong(null, 0L);
			MGL.setVSync(sync);
			Sim.begin();
			Objc.presentLog.clear();
			int made = 0;
			long tick = 0L, blocked = 0L;
			for (long from = System.nanoTime(), now; (now = System.nanoTime()) - from < 2500000000L; made++) {
				long work = 400000L;
				if (now - tick > 50000000L) {
					tick = now;
					work = 1500000L;
					field("ftUploads").setInt(null, 9);
				}
				while (System.nanoTime() - now < work) {
				}
				if (run == 3 && made % 400 == 399) {
					Win.width = Win.width == 64 ? 80 : 64; // resizes meanwhile
				}
				MGL.present();
				if (System.nanoTime() - now > 30000000L) {
					blocked++;
				}
			}
			int late = 0, n;
			double wait = 0;
			synchronized (Sim.class) {
				n = Sim.frames.size();
				for (int i = n / 2; i < n; i++) {
					late += Sim.frames.get(i)[1] - Sim.frames.get(i - 1)[1] > Sim.P * 3 / 2 ? 1 : 0;
					wait += (Sim.frames.get(i)[1] - Sim.frames.get(i)[0]) / 1e6 / (n - n / 2);
				}
			}
			String what = (sync ? "vsync" : "free " + MGL.freeK + " a refresh") + ", run " + run + ": " + made + " frames, " + n + " shown, late " + late
				+ String.format(", hand-over to screen %.1f ms", wait);
			System.err.println(what);
			check(n > 200 && late <= 30 && wait < 12.0, what);
			check(sync ? made - n < 5 : made > 2 * n, "frames made, " + what);
			check(Sim.badRelease == 0 && Sim.most <= 2, "no drawable released twice or hoarded (" + Sim.badRelease + ", " + Sim.most + ")");
			check(sync || logged("nextDrawable", render).isEmpty(), "vsync off: the render thread never asks for a drawable");
			check(blocked < 3, "never blocked for long: " + blocked);
		}
		Win.width = 64;
		MGL.freeOn = false; // back to the present thread: the fetched one is given back
		MGL.present();
		waitFor(() -> {
			try {
				return field("fetched").getLong(null) == 0L;
			} catch (Exception e) {
				return false;
			}
		});
		eq(field("fetched").getLong(null), 0L, "free off: the drawable is given back");
		Sim.on = false;
		MGL.beatOn = MGL.earlyOn = MGL.blendOn = false;
		MGL.gridMode = 0;
		MGL.gridReset();
	}

	/** lunar-beat: refreshes at 100, 200, ...; the frame has to be handed over by 5 after one. */
	private static void vsyncBeat() {
		for (long v : new long[] {0, 300, 900}) {
			eq(MGL.beatTarget(300, 310, 10, v, 100, 5), 400L, "beat: the refresh after the last one");
			eq(MGL.beatTarget(303, 310, 10, v, 100, 5), 400L, "beat: the last one read a little off");
			eq(MGL.beatTarget(300, 395, 10, v, 100, 5), 400L, "beat: just in time");
			eq(MGL.beatTarget(300, 396, 10, v, 100, 5), 500L, "beat: too late for it, the one after");
			eq(MGL.beatTarget(300, 830, 10, v, 100, 5), 900L, "beat: after a hitch");
			eq(MGL.beatTarget(400, 310, 10, v, 100, 5), 500L, "beat: one is left out after a late hand-over");
		}
		eq(MGL.freeStep(2, 8, 0), 3, "free: a step up is tried");
		eq(MGL.freeStep(3, 8, 6), 2, "free: and taken back");
		eq(MGL.freeStep(2, 8, 0), 2, "free: the next try comes later");
		eq(MGL.freeStep(2, 8, 5), 3, "free: a few late ones do not count");
		eq(MGL.freeStep(5, 2, 0), 2, "free: the game's limit");
		eq(MGL.freeStep(1, 8, 60), 1, "free: at least one");
		eq(MGL.beatDrainGap(15, 1000), 15L, "beat: drained long ago");
		eq(MGL.beatDrainGap(15, 20), 30L, "beat: drained again at once: wait longer");
		eq(MGL.beatDrainGap(1000, 20), 1200L, "beat: at most ten seconds");
		long ms = 1000000L;
		eq(MGL.beatBegin(100 * ms, 0, ms, 4 * ms, 0), 96 * ms, "beat: ticks not known: room for one");
		eq(MGL.beatBegin(100 * ms, 0, ms, 4 * ms, 200 * ms), 99 * ms, "beat: no tick due");
		eq(MGL.beatBegin(100 * ms, 0, ms, 4 * ms, 95 * ms), 96 * ms, "beat: a tick is due before");
		eq(MGL.beatBegin(100 * ms, 0, ms, 4 * ms, 98 * ms), 98 * ms - 300000L, "beat: due in between: left to the next frame");
		eq(MGL.beatBegin(100 * ms, 0, ms, ms / 2, 0), 99 * ms, "beat: never later than a frame without a tick");
	}

	private static int pick(int k, long workNs, long gpuNs) throws Exception {
		MGL.gridReset();
		MGL.gridMode = 1;
		field("gridK").setInt(null, k);
		field("gridUp").setInt(null, 100000); // the wait before a step up is over
		java.util.Arrays.fill((long[])field("gridBusy").get(null), workNs);
		java.util.Arrays.fill((long[])field("gridIdle").get(null), 0L);
		field("gpuRun").setLong(null, gpuNs);
		java.lang.reflect.Method m = MGL.class.getDeclaredMethod("gridPick", long.class);
		m.setAccessible(true);
		return (Integer)m.invoke(null, 8333333L);
	}

	private static int pickLimited(int fps, int k) throws Exception {
		java.lang.reflect.Field frame = field("paceLimitFrame"), limit = field("paceLimitFps");
		frame.setInt(null, field("frameNumber").getInt(null) - 1);
		limit.setInt(null, fps);
		int picked = pick(k, 500000L, 500000L);
		frame.setInt(null, -1);
		limit.setInt(null, 0);
		return picked;
	}

	/** lunar-unseen: a frame that is not shown is thrown away once the next one clears its picture, and drawn when anything needs it. */
	private static void unseen() throws Exception {
		MGL.setVSync(false);
		field("paceSync").setInt(null, 1);
		field("paceVsync").setLong(null, 1L);
		field("skipNow").setBoolean(null, true);
		eq(pick(0, 3000000L, 4500000L), 2, "unseen frames not drawn: the GPU's time counts once a refresh");
		eq(pick(0, 3000000L, 8200000L), 0, "unseen frames not drawn: a frame has to fit a refresh");
		eq(pick(0, 4500000L, 1000000L), 0, "unseen frames not drawn: too much work for two still runs free");
		field("skipNow").setBoolean(null, false);
		MGL.gridReset();
		MGL.gridMode = 0;
		MGL.lateOn = MGL.blendOn = false;
		MGL.paceAsync = true;
		MGL.setVSync(false);
		int tex = MGL.glGenTextures(), other = MGL.glGenTextures(), fb = MGL.glGenFramebuffers();
		for (int t : new int[] {other, tex}) {
			MGL.glBindTexture(0xDE1, t);
			MGL.glTexImage2D(0xDE1, 0, 0x8058, 64, 64, 0, 0x80E1, 0x8367, (java.nio.IntBuffer)null);
		}
		MGL.glBindFramebuffer(0x8D40, fb);
		MGL.glFramebufferTexture2D(0x8D40, 0x8CE0, 0xDE1, tex, 0);
		// what the next frame does first: 0 clears it, 1 draws on it, 2 copies from it and then clears it
		for (int first = 0; first < 3; first++) {
			for (int i = 0; i < 4; i++) {
				picture(fb, true, i == 3); // shown; the one after it knows that it may be held back
			}
			picture(fb, true, false);
			int gone = MGL.ftUnseen, sent = MGL.ftUnseenSent;
			if (first == 2) {
				MGL.glBindTexture(0xDE1, other);
				MGL.glCopyTexSubImage2D(0xDE1, 0, 0, 0, 0, 0, 64, 64);
			}
			picture(fb, first != 1, true);
			eq(MGL.ftUnseen - gone, first == 0 ? 1 : 0, "unseen frame thrown away, case " + first);
			eq(MGL.ftUnseenSent - sent, first == 0 ? 0 : 1, "unseen frame drawn after all, case " + first);
		}
		MGL.skipOn = false;
		picture(fb, true, true);
		int gone = MGL.ftUnseen, sent = MGL.ftUnseenSent;
		for (int i = 0; i < 5; i++) {
			picture(fb, true, false);
		}
		check(MGL.ftUnseen == gone && MGL.ftUnseenSent == sent, "skipUnseen=false: every frame is drawn");
		MGL.skipOn = true;
		MGL.glBindFramebuffer(0x8D40, 0);
	}

	private static void picture(int fb, boolean clear, boolean show) throws Exception {
		MGL.glBindFramebuffer(0x8D40, fb);
		if (clear) {
			MGL.glClear(0x4100);
		}
		MGL.glDisable(0xDE1);
		MGL.glBegin(7);
		for (int i = 0; i < 4; i++) {
			MGL.glVertex3f(i & 1, i >> 1, 0);
		}
		MGL.glEnd();
		field("paceSync").setInt(null, -1);
		field("presentDueAt").setLong(null, show ? 0L : Long.MAX_VALUE);
		field("presentIntervalReadAt").setLong(null, System.nanoTime());
		MGL.present();
	}

	/** lunar-pace: the trial from one to two frames per refresh allows for the core clocking down at one. */
	private static void gridTrial() throws Exception {
		MGL.setVSync(false);
		field("paceSync").setInt(null, 1);
		field("paceVsync").setLong(null, 1L);
		field("gridFront").setBoolean(null, true);
		eq(pick(1, 3000000L, 3000000L), 0, "async presents: never held at one per refresh");
		eq(pick(0, 3000000L, 3000000L), 2, "async presents: joins at two when it fits");
		eq(pick(0, 4500000L, 3000000L), 0, "async presents: too much work for two runs free");
		eq(pick(0, 3000000L, 4500000L), 0, "async presents: too long on the GPU for two runs free");
		MGL.gridReset();
		field("gridK").setInt(null, 2);
		field("gridWin").setInt(null, 64);
		field("gridWinAll").setInt(null, 64);
		java.lang.reflect.Method step = MGL.class.getDeclaredMethod("gridPick", long.class);
		step.setAccessible(true);
		eq((Integer)step.invoke(null, 8333333L), 0, "async presents: the step down from two runs free");
		eq(pickLimited(240, 2), 2, "a limit of 240 at 120 Hz: two per refresh");
		eq(pickLimited(255, 2), 2, "a limit of 255 at 120 Hz: two per refresh");
		eq(pickLimited(300, 2), 0, "a limit of 300 at 120 Hz: the ordinary limiter, not 240");
		eq(pickLimited(480, 4), 0, "a limit of 480 at 120 Hz: the ordinary limiter");
		eq(pickLimited(995, 0), 0, "a limit of 995 at 120 Hz: the ordinary limiter");
		int max = MGL.gridMax;
		MGL.gridMax = 1;
		eq(pick(1, 3000000L, 3000000L), 1, "frameGridMax=1 stays at one per refresh");
		MGL.gridMax = max;
		MGL.paceAsync = false;
		eq(pick(1, 3000000L, 5500000L), 2, "3 ms of work at one per refresh: try two");
		eq(pick(1, 4500000L, 5500000L), 2, "4.5 ms read at one per refresh: try two");
		eq(pick(1, 6500000L, 5500000L), 1, "6.5 ms: stay at one");
		MGL.paceAsync = true;
		eq(pick(2, 2700000L, 1000000L), 2, "above one per refresh the work counts in full");
		// lunar-late
		MGL.lateOn = true;
		eq(pick(0, 3000000L, 3000000L), 1, "late drawing: one per refresh");
		eq(pick(3, 500000L, 500000L), 1, "late drawing goes before the grid's own number");
		eq(pick(1, 7800000L, 3000000L), 1, "late drawing: held while a frame fits");
		eq(pick(1, 8200000L, 3000000L), 0, "late drawing: too much work for a refresh runs free");
		eq(pick(1, 3000000L, 8200000L), 0, "late drawing: too long on the GPU runs free");
		eq(pickLimited(120, 0), 1, "late drawing with a limit of 120 at 120 Hz");
		eq(pickLimited(300, 0), 1, "late drawing with a limit of 300 at 120 Hz");
		eq(pickLimited(60, 1), 0, "late drawing: a limit of 60 at 120 Hz keeps the ordinary limiter");
		MGL.lateOn = false;
		MGL.gridReset();
		field("paceSync").setInt(null, -1);
		MGL.setVSync(true);
	}

	public static void main(String[] args) throws Exception {
		isEnabled();
		getters();
		buffers();
		MGL.copyMax = 4096;
		joining();
		redTextures();
		pixelStore();
		readPixels();
		programsAndMouse();
		asyncPresent();
		gridTrial();
		unseen();
		System.out.println(checks + " checks, " + failures + " failures");
		System.exit(failures == 0 ? 0 : 1);
	}
}
