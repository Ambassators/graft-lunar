package dev.graft.legacy;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * TEST MOCK of dev.graft.legacy.Objc (never packaged). Pure Java: it does NOT load libgraft.dylib and touches no Metal.
 * Buffers are real off-heap memory, textures are byte arrays, every other Objective-C call returns a fresh fake handle.
 * Lets the Java-side logic of the patched MGL run under `java` without Graft's native library.
 */
final class Objc {
	private static final sun.misc.Unsafe U;
	private static final long ADDRESS_FIELD;
	private static final Constructor<?> DBB;

	static {
		try {
			Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			f.setAccessible(true);
			U = (sun.misc.Unsafe)f.get(null);
			ADDRESS_FIELD = U.objectFieldOffset(Buffer.class.getDeclaredField("address"));
			DBB = Class.forName("java.nio.DirectByteBuffer").getDeclaredConstructor(long.class, int.class);
			DBB.setAccessible(true); // needs --add-opens java.base/java.nio=ALL-UNNAMED
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private Objc() {
	}

	// ---- mock object model

	static final class MBuf {
		long addr, len;
		boolean released;
	}

	static final class MTex {
		int fmt, w, h, bpp;
		byte[] data;
	}

	static final Map<Long, MBuf> bufs = new HashMap<Long, MBuf>();
	static final Map<Long, MTex> texs = new HashMap<Long, MTex>();
	static final Map<Long, int[]> texDescs = new java.util.concurrent.ConcurrentHashMap<Long, int[]>();
	private static final Map<String, Long> selIds = new HashMap<String, Long>();
	private static final Map<Long, String> selNames = new java.util.concurrent.ConcurrentHashMap<Long, String>();
	private static long nextHandle = 0x1000;
	/** {buffer handle, offset, index} of every setVertexBuffer:offset:atIndex:, and draw markers {-1, count, 0}. */
	static final List<long[]> vbufLog = new ArrayList<long[]>();
	static final long[] vbufs = new long[31];
	static int draws;

	/** Present tests: "selector thread argument" of the calls below, in order; nextDrawable waits while the gate is there. */
	static final List<String> presentLog = java.util.Collections.synchronizedList(new ArrayList<String>());
	static volatile java.util.concurrent.CountDownLatch drawableGate;
	static volatile boolean noDrawable;

	private static synchronized long handle() {
		return nextHandle += 16;
	}

	private static long newBuf(long len, long src) {
		MBuf b = new MBuf();
		b.len = len;
		b.addr = U.allocateMemory(Math.max(1, len));
		U.setMemory(b.addr, Math.max(1, len), (byte)0);
		if (src != 0L) {
			U.copyMemory(src, b.addr, len);
		}
		long h = handle();
		bufs.put(h, b);
		return h;
	}

	private static long dispatch(long self, long sel, long a, long b, long c, long d) {
		String s = selNames.get(sel);
		if (s == null) {
			throw new IllegalStateException("unknown selector " + sel);
		}
		if (Sim.on) {
			switch (s) {
				case "nextDrawable": presentLog.add(s + ' ' + Thread.currentThread().getName() + " 0"); return Sim.nextDrawable();
				case "retain": Sim.retain(self, 1); return self;
				case "release": case "autorelease": Sim.retain(self, -1); break;
				case "presentDrawable:": Sim.present(a); break;
				case "maximumFramesPerSecond": return 120L;
				case "respondsToSelector:": return 1L;
				case "styleMask": return 1L << 14;
				case "valueForKey:": case "stringValue": return s.equals("stringValue") ? self : a;
				default:
			}
		}
		switch (s) {
			case "nextDrawable": {
				presentLog.add(s + ' ' + Thread.currentThread().getName() + " 0");
				java.util.concurrent.CountDownLatch gate = drawableGate;
				if (gate != null) {
					try {
						gate.await();
					} catch (InterruptedException e) {
						throw new IllegalStateException(e);
					}
				}
				return noDrawable ? 0L : handle();
			}
			case "encodeSignalEvent:value:":
			case "encodeWaitForEvent:value:": presentLog.add(s + ' ' + Thread.currentThread().getName() + ' ' + b); return 0L;
			case "presentDrawable:": presentLog.add(s + ' ' + Thread.currentThread().getName() + " 0"); return 0L;
			case "newBufferWithLength:options:": return newBuf(a, 0L);
			case "newBufferWithBytes:length:options:": return newBuf(b, a);
			case "contents": return bufs.get(self).addr;
			case "length": return bufs.get(self).len;
			case "release": {
				MBuf m = bufs.get(self);
				if (m != null) {
					m.released = true; // memory kept: a real command buffer would still hold it
				}
				return 0L;
			}
			case "texture2DDescriptorWithPixelFormat:width:height:mipmapped:": {
				long h = handle();
				texDescs.put(h, new int[] {(int)a, (int)b, (int)c});
				return h;
			}
			case "newTextureWithDescriptor:": {
				int[] desc = texDescs.get(a);
				MTex t = new MTex();
				t.fmt = desc[0];
				t.w = desc[1];
				t.h = desc[2];
				t.bpp = desc[0] == 10 ? 1 : 4;
				t.data = new byte[t.w * t.h * t.bpp];
				long h = handle();
				texs.put(h, t);
				return h;
			}
			case "width": return texs.containsKey(self) ? texs.get(self).w : 0;
			case "height": return texs.containsKey(self) ? texs.get(self).h : 0;
			case "setVertexBuffer:offset:atIndex:": vbufLog.add(new long[] {a, b, c}); vbufs[(int)c] = a; return 0L;
			case "setVertexBufferOffset:atIndex:": vbufLog.add(new long[] {vbufs[(int)b], a, b}); return 0L;
			case "drawPrimitives:vertexStart:vertexCount:": draws++; vbufLog.add(new long[] {-1, c, 0}); return 0L;
			default: return handle();
		}
	}

	// ---- Objective-C runtime

	static long objc_getClass(String name) {
		return handle();
	}

	static synchronized long sel_registerName(String name) {
		Long id = selIds.get(name);
		if (id == null) {
			selIds.put(name, id = handle());
			selNames.put(id, name);
		}
		return id;
	}

	static String object_getClassName(long obj) {
		return "Mock";
	}

	static long objc_autoreleasePoolPush() {
		return 1L;
	}

	static void objc_autoreleasePoolPop(long pool) {
	}

	static long objc_msgSend(long self, long sel) {
		return dispatch(self, sel, 0, 0, 0, 0);
	}

	static long objc_msgSend(long self, long sel, long a) {
		return dispatch(self, sel, a, 0, 0, 0);
	}

	static long objc_msgSend(long self, long sel, long a, long b) {
		return dispatch(self, sel, a, b, 0, 0);
	}

	static long objc_msgSend(long self, long sel, long a, long b, long c) {
		return dispatch(self, sel, a, b, c, 0);
	}

	static long objc_msgSend(long self, long sel, long a, long b, long c, long d) {
		return dispatch(self, sel, a, b, c, d);
	}

	static long objc_msgSend(long self, long sel, long a, long b, long c, long d, long e) {
		if ("drawIndexedPrimitives:indexCount:indexType:indexBuffer:indexBufferOffset:".equals(selNames.get(sel))) {
			draws++;
			vbufLog.add(new long[] {-1, b, 0});
		}
		return 0L;
	}

	static long objc_msgSend(long self, long sel, long a, long b, long c, long d, long e, long f, long g, long h) {
		if (b > 0) { // drawIndexed...baseVertex:baseInstance:
			draws++;
			vbufLog.add(new long[] {-1, b, 0});
		}
		return 0L;
	}

	static long objc_msgSend(long self, long sel, String s) {
		return handle();
	}

	static long objc_msgSend(long self, long sel, double a) {
		return 0L;
	}

	static long objc_msgSend(long self, long sel, float a, float b, float c) {
		return 0L;
	}

	static int cursorHooks;

	/** Lunar's library "loads" after the first grab. */
	static boolean cursorHook() {
		return ++cursorHooks > 1;
	}

	static void setGrabbed(boolean grabbed) {
	}

	static void mousePos(int[] out) {
	}

	static boolean threadPriority(int priority) {
		return true;
	}

	static String utf8(long nsString) {
		if (Sim.on && Sim.strings.containsKey(nsString)) {
			return Sim.number(nsString);
		}
		return "MockDevice";
	}

	// ---- memory

	static long address(Buffer directBuffer) {
		return directBuffer.isDirect() ? U.getLong(directBuffer, ADDRESS_FIELD) : 0L;
	}

	static ByteBuffer wrap(long address, long length) {
		try {
			return (ByteBuffer)DBB.newInstance(address, (int)length);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	static void memcpy(long dst, long src, long length) {
		U.copyMemory(src, dst, length);
	}

	static ByteBuffer view(long address, long length) {
		return wrap(address, length).order(ByteOrder.nativeOrder());
	}

	// ---- Metal

	static long createDevice() {
		return handle();
	}

	static void viewport(long encoder, double x, double y, double w, double h) {
	}

	static void scissor(long encoder, long x, long y, long w, long h) {
	}

	static void clearColor(long attachment, double r, double g, double b, double a) {
	}

	static void drawableSize(long layer, double w, double h) {
	}

	static void bufToTex(long blit, long buf, long off, long bytesPerRow, long bytesPerImage, long w, long h, long tex, long level, long x, long y) {
		MBuf b = bufs.get(buf);
		MTex t = texs.get(tex);
		if (level != 0) {
			return;
		}
		if (x < 0 || y < 0 || x + w > t.w || y + h > t.h) {
			throw new IllegalStateException("mock Metal: blit outside the texture");
		}
		if (bytesPerRow != w * t.bpp) {
			throw new IllegalStateException("mock Metal: bytesPerRow " + bytesPerRow + " for width " + w + " bpp " + t.bpp);
		}
		if (off + bytesPerRow * h > b.len) {
			throw new IllegalStateException("mock Metal: blit source past the buffer");
		}
		for (int row = 0; row < h; row++) {
			for (int i = 0; i < w * t.bpp; i++) {
				t.data[(int)(((y + row) * t.w + x) * t.bpp + i)] = U.getByte(b.addr + off + row * bytesPerRow + i);
			}
		}
	}

	static void texToBuf(long blit, long tex, long level, long x, long y, long w, long h, long buf, long off, long bytesPerRow, long bytesPerImage) {
		MBuf b = bufs.get(buf);
		MTex t = texs.get(tex);
		if (x < 0 || y < 0 || x + w > t.w || y + h > t.h) {
			throw new IllegalStateException("mock Metal: read outside the texture");
		}
		for (int row = 0; row < h; row++) {
			for (int i = 0; i < w * t.bpp; i++) {
				U.putByte(b.addr + off + row * bytesPerRow + i, t.data[(int)(((y + row) * t.w + x) * t.bpp + i)]);
			}
		}
	}

	static void texToTex(long blit, long src, long x, long y, long w, long h, long dst, long level, long dx, long dy) {
	}

	// ---- helpers (as in the real class)

	static long sel(String name) {
		return sel_registerName(name);
	}

	static long cls(String name) {
		return objc_getClass(name);
	}

	static long send(long self, String sel) {
		return objc_msgSend(self, sel(sel));
	}

	static long send(long self, String sel, long a) {
		return objc_msgSend(self, sel(sel), a);
	}

	static long send(long self, String sel, long a, long b) {
		return objc_msgSend(self, sel(sel), a, b);
	}

	static long nsString(String s) {
		long h = handle();
		Sim.strings.put(h, s);
		return h;
	}

	static String string(long nsString) {
		return utf8(nsString);
	}
}
