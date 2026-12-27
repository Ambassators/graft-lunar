package dev.graft.legacy;

import static dev.graft.legacy.Objc.cls;
import static dev.graft.legacy.Objc.nsString;
import static dev.graft.legacy.Objc.objc_msgSend;
import static dev.graft.legacy.Objc.sel;
import static dev.graft.legacy.Objc.send;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Glass shapes and smooth text over what is on the screen so far, for {@link SettingsPanel}. Encoded straight into Metal
 * between two of the game's render passes: no GL call is made and no GL state changes, the next GL draw opens a new pass
 * and sends its own state as after any other break.
 *
 * One frame: {@link #begin}, then shapes and text in the order they lie on each other, then {@link #end}, which encodes:
 * the picture halved a few times and blurred twice, a little for the space between the tiles and more for the glass; one
 * pass with everything but the lenses, whose tiles show that blur bent at their edges; a copy of the tiles; one pass with
 * the lenses (knobs, the pill on a row of labels), which bend that copy, so the labels and tracks under them included. Positions are pixels from the top left corner of the screen.
 */
final class Glass {
	private static final int FLOATS = 20; // floats of an Item in glass.metal
	private static final int TEXT = 0, FLAT = 1, TILE = 2, LENS = 3, BEHIND = 4;
	private static final int R8 = 10, ATLAS_W = 2048, ATLAS_MAX = 4096;

	private Glass() {
	}

	// ---------------------------------------------------------------- the frame

	private static final long[] target = new long[8];
	static int width, height; // of the screen, in pixels
	private static float unit;
	private static final float[][] items = {new float[FLOATS * 64], new float[FLOATS * 8]}; // below the lenses, lenses
	private static final int[] used = new int[2];
	private static final float[] clip = new float[4];
	private static final int[] copy = new int[4]; // what lenses may look at: x, y, width, height in pixels of the target
	private static final ByteBuffer scene = buffer(80), blurB = buffer(16);
	private static ByteBuffer itemB = buffer(FLOATS * 4 * 96);

	private static ByteBuffer buffer(int bytes) {
		return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
	}

	/** False = there is no picture to draw on. */
	static boolean begin() {
		if (!MGL.target(target) || target[6] < 16 || target[7] < 16) {
			return false;
		}
		width = (int)target[6];
		height = (int)target[7];
		used[0] = used[1] = 0;
		copy[2] = copy[3] = 0;
		fade = 1F;
		noClip();
		return true;
	}

	/** Pixels per layout point: text is rasterised for it, shadows, rims and the blur follow it. */
	static void unit(float pixels) {
		if (pixels != unit) {
			unit = pixels;
			clearText();
		}
	}

	static void clip(float x, float y, float w, float h) {
		clip[0] = x;
		clip[1] = y;
		clip[2] = x + w;
		clip[3] = y + h;
	}

	static void noClip() {
		clip[0] = clip[1] = -1e6f;
		clip[2] = clip[3] = 1e6f;
	}

	private static float fade = 1F;

	/** How much there is of everything that follows: 0 to 1, until the next frame. */
	static void fade(float share) {
		fade = share;
	}

	private static void item(int list, float x, float y, float w, float h, float radius, int kind, float a, float b, int color, float alpha,
			float u0, float u1, float u2, float u3) {
		int at = used[list]++ * FLOATS;
		if (at + FLOATS > items[list].length) {
			items[list] = Arrays.copyOf(items[list], items[list].length * 2);
		}
		float[] f = items[list];
		f[at] = x;
		f[at + 1] = y;
		f[at + 2] = w;
		f[at + 3] = h;
		f[at + 4] = Math.min(radius, Math.min(w, h) / 2F);
		f[at + 5] = kind;
		f[at + 6] = a;
		f[at + 7] = b;
		f[at + 8] = (color >> 16 & 255) / 255F;
		f[at + 9] = (color >> 8 & 255) / 255F;
		f[at + 10] = (color & 255) / 255F;
		f[at + 11] = alpha;
		f[at + 12] = u0;
		f[at + 13] = u1;
		f[at + 14] = u2;
		f[at + 15] = u3;
		System.arraycopy(clip, 0, f, at + 16, 4);
		if (fade < 1F) {
			f[at + (kind == TEXT || kind == FLAT ? 11 : 15)] *= fade;
			if (kind == FLAT) {
				f[at + 6] *= fade;
				f[at + 7] *= fade;
			}
		}
	}

	/** The part of the screen that lenses work on: all the tiles. */
	static void lensArea(float x, float y, float w, float h) {
		int m = Math.round(16F * unit); // a knob's shadow and the bent edge look a little past it
		copy[0] = Math.max(0, (int)(target[4] + x) - m);
		copy[1] = Math.max(0, (int)(target[5] + height - y - h) - m);
		copy[2] = (int)Math.min(target[2] - copy[0], (int)w + 2 * m);
		copy[3] = (int)Math.min(target[3] - copy[1], (int)h + 2 * m);
	}

	/** The game, blurred a little and darkened, over the game itself. alpha: 0 = sharp. */
	static void behind(float dark, float alpha) {
		item(0, 0, 0, width, height, 0F, BEHIND, 0F, 0F, 0, dark, 0F, 0F, 0F, alpha);
	}

	/** A piece of glass. corner: 2 = round, more = squarer; lit: 0 to 1; color, paint: a coat over the glass. */
	static void tile(float x, float y, float w, float h, float radius, float corner, float lit, int color, float paint, float alpha) {
		item(0, x, y, w, h, radius, TILE, corner, lit, color, paint, 0F, 0F, 0F, alpha);
	}

	/** A plain shape on the glass. rim: how brightly its edge catches the light; sunk: shade inside its upper edge. */
	static void shape(float x, float y, float w, float h, float radius, int color, float alpha, float rim, float sunk) {
		item(0, x, y, w, h, radius, FLAT, rim, sunk, color, alpha, 0F, 0F, 0F, 0F);
	}

	/** As {@link #shape}, running into a second colour at the lower edge. */
	static void shape(float x, float y, float w, float h, float radius, int color, int lower, float alpha, float rim, float sunk) {
		item(0, x, y, w, h, radius, FLAT, rim, sunk, color, alpha, (lower >> 16 & 255) / 255F, (lower >> 8 & 255) / 255F, (lower & 255) / 255F, 1F);
	}

	/** A piece of glass that floats on a tile. clear: 0 = a white knob, 1 = glass; zoom: 0 to 1; tint: white in the glass. */
	static void lens(float x, float y, float w, float h, float clear, float zoom, float tint, float alpha) {
		item(1, x, y, w, h, h / 2F, LENS, clear, zoom, 0xFFFFFF, tint, 0F, 0F, 0F, alpha);
	}

	// ---------------------------------------------------------------- Metal

	private static long lib, halfPipe, blurPipe, glassPipe;
	private static int glassFormat;
	private static final long[] half = new long[4], blur = new long[4]; // each half the size of the one before; the last one blurred: a pass each way, a little and more
	private static int halves, halfW, halfH;
	private static long copyTex, atlasTex;
	private static int copyW, copyH, atlasTexH;

	private static long pipeline(String vertex, String fragment, int format, boolean mix) {
		if (lib == 0L) {
			lib = MGL.library("glass.metal");
		}
		long v = send(lib, "newFunctionWithName:", nsString(vertex)), f = send(lib, "newFunctionWithName:", nsString(fragment));
		long pd = send(send(cls("MTLRenderPipelineDescriptor"), "alloc"), "init");
		send(pd, "setVertexFunction:", v);
		send(pd, "setFragmentFunction:", f);
		long ca = MGL.attachment(pd);
		send(ca, "setPixelFormat:", format);
		if (mix) {
			send(ca, "setBlendingEnabled:", 1L);
			send(ca, "setSourceRGBBlendFactor:", 4L); // source alpha
			send(ca, "setDestinationRGBBlendFactor:", 5L); // one minus source alpha
			send(ca, "setWriteMask:", 14L); // the target's alpha stays as the game left it
		}
		long p = MGL.newPipeline(pd);
		send(v, "release");
		send(f, "release");
		if (p == 0L) {
			throw new IllegalStateException("no pipeline " + fragment);
		}
		return p;
	}

	private static long texture(int w, int h, int format) {
		long t = MGL.newTexture(w, h, 1, format);
		if (t == 0L) {
			throw new IllegalStateException("no texture " + w + "x" + h);
		}
		return t;
	}

	private static long pass(long to, boolean keep) {
		long rpd = send(cls("MTLRenderPassDescriptor"), "renderPassDescriptor");
		long ca = MGL.attachment(rpd);
		send(ca, "setTexture:", to);
		send(ca, "setLoadAction:", keep ? 1L : 0L);
		send(ca, "setStoreAction:", 1L);
		long e = send(MGL.cmd(), "renderCommandEncoderWithDescriptor:", rpd);
		if (e == 0L) {
			throw new IllegalStateException("no encoder");
		}
		return e;
	}

	/** Fills a texture. */
	private static void fill(long to, long pipe, long from, float x, float y, float sigma) {
		long e = pass(to, false);
		try {
			send(e, "setRenderPipelineState:", pipe);
			send(e, "setFragmentTexture:atIndex:", from, 0L);
			blurB.putFloat(0, x).putFloat(4, y).putFloat(8, sigma);
			objc_msgSend(e, sel("setFragmentBytes:length:atIndex:"), Objc.address(blurB), 16L, 0L);
			objc_msgSend(e, sel("drawPrimitives:vertexStart:vertexCount:"), 3L, 0L, 3L);
		} finally {
			send(e, "endEncoding");
		}
	}

	/** Everything the frame needs, before anything is encoded: what can go wrong goes wrong here. */
	private static void prepare() {
		int format = (int)target[1], w = (int)target[2], h = (int)target[3];
		if (halfPipe == 0L) {
			halfPipe = pipeline("gfull", "ghalf", 80, false);
			blurPipe = pipeline("gfull", "gblur", 80, false);
		}
		if (glassPipe == 0L || glassFormat != format) {
			MGL.releaseObject(glassPipe);
			glassPipe = 0L;
			glassPipe = pipeline("gvert", "gfrag", format, true);
			glassFormat = format;
		}
		int n = Math.max(1, Math.min(3, (int)Math.round(Math.log(unit) / Math.log(2.0))));
		if (halfW != w || halfH != h || halves != n || half[0] == 0L) {
			releaseBlur();
			int hw = w, hh = h;
			for (int i = 0; i < n; i++) {
				half[i] = texture(hw = Math.max(1, hw / 2), hh = Math.max(1, hh / 2), 80);
			}
			for (int i = 0; i < blur.length; i++) {
				blur[i] = texture(hw, hh, 80);
			}
			halves = n;
			halfW = w;
			halfH = h;
		}
		if (used[1] > 0 && (copyTex == 0L || copyW < copy[2] || copyH < copy[3] || glassFormat != copyFormat)) {
			MGL.releaseObject(copyTex);
			copyTex = 0L;
			copyTex = texture(copyW = copy[2] + 63 & ~63, copyH = copy[3] + 63 & ~63, format);
			copyFormat = format;
		}
		uploadText();
	}

	private static int copyFormat;
	private static final float BEHIND_BLUR = 1.8F, TILE_BLUR = 3.4F; // sigma in points; the second comes on top of the first

	/** alpha and scale (around the middle of the screen) are those of the opening animation; fade: soft edge of the clip, in pixels. */
	static void end(float alpha, float scale, float fade) {
		prepare();
		MGL.endEncoders();
		int w = (int)target[2], h = (int)target[3];
		long from = target[0];
		for (int i = 0; i < halves; i++) {
			fill(half[i], halfPipe, from, 0F, 0F, 1F);
			from = half[i];
		}
		float tx = 1F / Math.max(1, w >> halves), ty = 1F / Math.max(1, h >> halves), points = unit / (1 << halves);
		fill(blur[0], blurPipe, from, tx, 0F, BEHIND_BLUR * points);
		fill(blur[1], blurPipe, blur[0], 0F, ty, BEHIND_BLUR * points);
		fill(blur[2], blurPipe, blur[1], tx, 0F, TILE_BLUR * points);
		fill(blur[3], blurPipe, blur[2], 0F, ty, TILE_BLUR * points);
		scene.asFloatBuffer().put(new float[] {width, height, target[4], target[5], w, h, width / 2F, height / 2F, copy[0], copy[1], copyW, copyH,
			ATLAS_W, atlasTexH, scale, alpha, unit, Math.max(fade, 0.01F)});
		draw(0);
		if (used[1] > 0 && copy[2] > 0 && copy[3] > 0) {
			long b = send(MGL.cmd(), "blitCommandEncoder");
			if (b == 0L) {
				throw new IllegalStateException("no blit encoder");
			}
			Objc.texToTex(b, target[0], copy[0], copy[1], copy[2], copy[3], copyTex, 0, 0, 0);
			send(b, "endEncoding");
			draw(1);
		}
	}

	private static void draw(int list) {
		int bytes = used[list] * FLOATS * 4;
		if (bytes == 0) {
			return;
		}
		if (itemB.capacity() < bytes) {
			itemB = buffer(bytes * 2);
		}
		itemB.asFloatBuffer().put(items[list], 0, used[list] * FLOATS);
		MGL.copyIn(Objc.address(itemB), bytes);
		long e = pass(target[0], true), s = Objc.address(scene);
		try {
			send(e, "setRenderPipelineState:", glassPipe);
			objc_msgSend(e, sel("setVertexBuffer:offset:atIndex:"), MGL.rBuf, MGL.rOff, 0L);
			objc_msgSend(e, sel("setFragmentBuffer:offset:atIndex:"), MGL.rBuf, MGL.rOff, 0L);
			objc_msgSend(e, sel("setVertexBytes:length:atIndex:"), s, 80L, 1L);
			objc_msgSend(e, sel("setFragmentBytes:length:atIndex:"), s, 80L, 1L);
			send(e, "setFragmentTexture:atIndex:", blur[3], 0L);
			send(e, "setFragmentTexture:atIndex:", blur[1], 1L);
			send(e, "setFragmentTexture:atIndex:", copyTex != 0L ? copyTex : half[0], 2L);
			send(e, "setFragmentTexture:atIndex:", atlasTex != 0L ? atlasTex : half[0], 3L);
			objc_msgSend(e, sel("drawPrimitives:vertexStart:vertexCount:instanceCount:"), 4L, 0L, 4L, used[list]);
		} finally {
			send(e, "endEncoding");
		}
	}

	private static void releaseBlur() {
		for (int i = 0; i < half.length; i++) {
			MGL.releaseObject(half[i]);
			half[i] = 0L;
		}
		for (int i = 0; i < blur.length; i++) {
			MGL.releaseObject(blur[i]);
			blur[i] = 0L;
		}
	}

	/** The screen is closed: every texture goes, the pipelines (a few KB) stay. */
	static void release() {
		releaseBlur();
		MGL.releaseObject(copyTex);
		copyTex = 0L;
		clearText();
		atlas = null;
	}

	// ---------------------------------------------------------------- text

	// The system font, drawn by AppKit's string drawing into a plain grey bitmap: no window, view or run loop is involved,
	// and it is allowed on any thread that brings its own graphics context. (java.awt would bring its own AppKit
	// connection into a process whose event loop is Graft's.) A line is drawn once, whole, at the pixel size it is shown
	// at, and kept until the size changes or the screen closes. NSInvocation passes the CGRect and CGSize structs and the
	// doubles that Objc.objc_msgSend has no signature for, so the native library needs no change.

	enum Font {
		HEAD(13F, 0.3), // size in points, NSFontWeight: semibold
		VALUE(13F, 0.23),
		LABEL(12.5F, 0.23),
		BODY(12F, 0.1),
		ICON(15F, 0.3), // of the symbols: what they are sized as
		SMALL(12.5F, 0.3);

		final float size;
		final double weight;

		Font(float size, double weight) {
			this.size = size;
			this.weight = weight;
		}
	}

	private static final class Line {
		int x, y, w, h, base; // in the atlas; base: the baseline's distance from the top
	}

	private static final Map<String, Line> lines = new HashMap<String, Line>();
	private static final Map<String, Float> widths = new HashMap<String, Float>();
	private static final long[] fonts = new long[Font.values().length]; // NSDictionary: font and white
	private static final int[] asc = new int[fonts.length], desc = new int[fonts.length];
	private static ByteBuffer atlas;
	private static int atlasH, penX, penY, rowH, sentY; // rows from sentY on have not been uploaded
	private static final ByteBuffer arg = buffer(64), out = buffer(64), plane = buffer(8);

	private static void clearText() {
		lines.clear();
		widths.clear();
		for (int i = 0; i < fonts.length; i++) {
			MGL.releaseObject(fonts[i]);
			fonts[i] = 0L;
		}
		MGL.releaseObject(atlasTex);
		atlasTex = 0L;
		atlasTexH = atlasH = penX = penY = rowH = sentY = 0;
	}

	/** Any Objective-C method: arguments are Long (integers, objects, BOOL), Double or double[] (a struct). The result is in out. */
	private static void invoke(long self, String name, Object... args) {
		long sig = send(self, "methodSignatureForSelector:", sel(name));
		if (sig == 0L) {
			throw new IllegalStateException("no method " + name);
		}
		long inv = send(cls("NSInvocation"), "invocationWithMethodSignature:", sig);
		send(inv, "setSelector:", sel(name));
		for (int i = 0; i < args.length; i++) {
			if (args[i] instanceof double[]) {
				double[] d = (double[])args[i];
				for (int k = 0; k < d.length; k++) {
					arg.putDouble(k * 8, d[k]);
				}
			} else if (args[i] instanceof Double) {
				arg.putDouble(0, (Double)args[i]);
			} else {
				arg.putLong(0, (Long)args[i]);
			}
			send(inv, "setArgument:atIndex:", Objc.address(arg), i + 2);
		}
		send(inv, "invokeWithTarget:", self);
		long bytes = send(sig, "methodReturnLength");
		if (bytes > 0L && bytes <= out.capacity()) {
			send(inv, "getReturnValue:", Objc.address(out));
		}
	}

	private static long style(Font font) {
		int i = font.ordinal();
		if (fonts[i] == 0L) {
			invoke(cls("NSFont"), font == Font.VALUE ? "monospacedDigitSystemFontOfSize:weight:" : "systemFontOfSize:weight:",
				(double)(font.size * unit), font.weight);
			long f = out.getLong(0);
			if (f == 0L) {
				throw new IllegalStateException("no system font");
			}
			invoke(f, "ascender");
			asc[i] = (int)Math.ceil(out.getDouble(0));
			invoke(f, "descender");
			desc[i] = (int)Math.ceil(-out.getDouble(0));
			long d = send(send(cls("NSMutableDictionary"), "alloc"), "init");
			send(d, "setObject:forKey:", f, nsString("NSFont"));
			send(d, "setObject:forKey:", send(cls("NSColor"), "whiteColor"), nsString("NSColor"));
			fonts[i] = d;
		}
		return fonts[i];
	}

	/** Width of a text in pixels. */
	static float textWidth(String text, Font font) {
		String key = font.ordinal() + text;
		Float w = widths.get(key);
		if (w == null) {
			invoke(nsString(text), "sizeWithAttributes:", style(font));
			widths.put(key, w = (float)out.getDouble(0));
		}
		return w;
	}

	/** Breaks a text into lines of at most this many pixels; a word or two alone in the last line get company. */
	static List<String> wrap(String text, Font font, float max) {
		List<String> r = broken(text, font, max);
		for (float m = max; r.size() > 1 && m > max * 0.7F && textWidth(r.get(r.size() - 1), font) < max * 0.25F; ) {
			List<String> even = broken(text, font, m -= max * 0.05F);
			if (even.size() > r.size()) {
				break;
			}
			r = even;
		}
		return r;
	}

	private static List<String> broken(String text, Font font, float max) {
		List<String> r = new ArrayList<String>();
		String line = "";
		for (String word : text.split(" ")) {
			String longer = line.isEmpty() ? word : line + " " + word;
			if (!line.isEmpty() && textWidth(longer, font) > max) {
				r.add(line);
				line = word;
			} else {
				line = longer;
			}
		}
		r.add(line);
		return r;
	}

	private static Line line(String text, Font font) {
		String key = font.ordinal() + text;
		Line l = lines.get(key);
		if (l != null) {
			return l;
		}
		if (font == Font.ICON || font == Font.SMALL) {
			return symbol(key, text, font);
		}
		long attributes = style(font);
		int pad = 2, w = Math.min(ATLAS_W, (int)Math.ceil(textWidth(text, font)) + 2 * pad);
		int h = asc[font.ordinal()] + desc[font.ordinal()] + 2 * pad;
		l = place(w, h);
		l.base = pad + asc[font.ordinal()];
		// A bitmap over just the rows of this line, so that whatever the font does stays within them.
		draw(Objc.address(atlas) + (long)l.y * ATLAS_W, ATLAS_W, h, 1, nsString(text), "drawWithRect:options:attributes:", // without options the origin is the baseline
			new double[] {l.x + pad, h - l.base, 0.0, 0.0}, 0L, attributes);
		lines.put(key, l);
		return l;
	}

	/** Room for so many pixels in the atlas. */
	private static Line place(int w, int h) {
		if (penX + w > ATLAS_W) {
			penX = 0;
			penY += rowH;
			rowH = 0;
		}
		if (penY + h > atlasH) {
			grow(penY + h);
		}
		Line l = new Line();
		l.x = penX;
		l.y = penY;
		l.w = w;
		l.h = h;
		penX += w;
		rowH = Math.max(rowH, h);
		sentY = Math.min(sentY, l.y);
		return l;
	}

	/**
	 * Has AppKit draw into a bitmap at this address: calls that method with these arguments. One byte per pixel, white on
	 * black, or four with the coverage in the last.
	 */
	private static void draw(long to, int w, int h, int bytes, long self, String method, Object... args) {
		plane.putLong(0, to);
		long rep = send(cls("NSBitmapImageRep"), "alloc");
		invoke(rep, "initWithBitmapDataPlanes:pixelsWide:pixelsHigh:bitsPerSample:samplesPerPixel:hasAlpha:isPlanar:colorSpaceName:bytesPerRow:bitsPerPixel:",
			Objc.address(plane), (long)w, (long)h, 8L, (long)bytes, bytes == 4 ? 1L : 0L, 0L,
			nsString(bytes == 4 ? "NSDeviceRGBColorSpace" : "NSDeviceWhiteColorSpace"), (long)w * bytes, 8L * bytes);
		rep = out.getLong(0);
		long context = rep == 0L ? 0L : send(cls("NSGraphicsContext"), "graphicsContextWithBitmapImageRep:", rep);
		if (context == 0L) {
			throw new IllegalStateException("no bitmap for text");
		}
		send(cls("NSGraphicsContext"), "saveGraphicsState");
		try {
			send(cls("NSGraphicsContext"), "setCurrentContext:", context);
			invoke(self, method, args);
			send(context, "flushGraphics");
		} finally {
			send(cls("NSGraphicsContext"), "restoreGraphicsState");
			send(rep, "release");
		}
	}

	/** One of the system's symbols; an empty place where the system does not have it (macOS 11 and older). */
	private static Line symbol(String key, String name, Font font) {
		Line l = null;
		long images = cls("NSImage"), configs = Objc.objc_getClass("NSImageSymbolConfiguration");
		if (configs != 0L && has(configs, "configurationWithPointSize:weight:") && has(images, "imageWithSystemSymbolName:accessibilityDescription:")) {
			invoke(configs, "configurationWithPointSize:weight:", (double)(font.size * unit), font.weight);
			long size = out.getLong(0);
			long image = send(images, "imageWithSystemSymbolName:accessibilityDescription:", nsString(name), 0L);
			image = image == 0L ? 0L : send(image, "imageWithSymbolConfiguration:", size);
			if (image != 0L) {
				invoke(image, "size");
				double w = out.getDouble(0), h = out.getDouble(8);
				l = place((int)Math.ceil(w) + 4, (int)Math.ceil(h) + 4);
				ByteBuffer b = buffer(l.w * l.h * 4);
				draw(Objc.address(b), l.w, l.h, 4, image, "drawInRect:", new double[] {2.0, 2.0, w, h});
				for (int i = 0; i < l.w * l.h; i++) {
					atlas.put((l.y + i / l.w) * ATLAS_W + l.x + i % l.w, b.get(i * 4 + 3));
				}
			}
		}
		if (l == null) {
			l = new Line();
		}
		lines.put(key, l);
		return l;
	}

	private static boolean has(long cls, String method) {
		return (send(cls, "respondsToSelector:", sel(method)) & 255L) != 0L;
	}

	private static void grow(int need) {
		int h = Math.max(256, atlasH);
		while (h < need) {
			h *= 2;
		}
		if (h > ATLAS_MAX) {
			throw new IllegalStateException("too much text");
		}
		ByteBuffer b = buffer(ATLAS_W * h);
		if (atlas != null && atlasH > 0) {
			Objc.memcpy(Objc.address(b), Objc.address(atlas), (long)atlasH * ATLAS_W);
		}
		atlas = b;
		atlasH = h;
		sentY = 0; // into a new texture
	}

	private static void uploadText() {
		if (atlasH == 0) {
			return;
		}
		if (atlasTexH != atlasH || atlasTex == 0L) {
			MGL.releaseObject(atlasTex);
			atlasTex = 0L;
			atlasTex = texture(ATLAS_W, atlasH, R8);
			atlasTexH = atlasH;
			sentY = 0;
		}
		int end = penY + rowH;
		if (sentY >= end) {
			return;
		}
		int rows = end - sentY;
		MGL.copyIn(Objc.address(atlas) + (long)sentY * ATLAS_W, (long)rows * ATLAS_W);
		MGL.endEncoders();
		long b = send(MGL.cmd(), "blitCommandEncoder");
		if (b == 0L) {
			throw new IllegalStateException("no blit encoder");
		}
		Objc.bufToTex(b, MGL.rBuf, MGL.rOff, ATLAS_W, (long)rows * ATLAS_W, ATLAS_W, rows, atlasTex, 0, 0, sentY);
		send(b, "endEncoding");
		sentY = end;
	}

	/** One line of text with its left end at x, on this baseline; both are moved to whole pixels, where it is sharp. */
	static void text(String text, Font font, float x, float baseline, int color, float alpha) {
		if (alpha <= 0F || text.isEmpty()) {
			return;
		}
		Line l = line(text, font);
		item(0, Math.round(x) - 2, Math.round(baseline) - l.base, l.w, l.h, 0F, TEXT, 0F, 0F, color, alpha, l.x, l.y, l.w, l.h);
	}

	/** A symbol (ICON or SMALL) with its middle here. */
	static void icon(String name, Font font, float x, float y, int color, float alpha) {
		if (alpha <= 0F) {
			return;
		}
		Line l = line(name, font);
		if (l.w > 0) {
			item(0, Math.round(x - l.w / 2F), Math.round(y - l.h / 2F), l.w, l.h, 0F, TEXT, 0F, 0F, color, alpha, l.x, l.y, l.w, l.h);
		}
	}

	/** Baseline that puts the capitals of a font in the middle of a row around y. */
	static float baseline(Font font, float y) {
		return y + font.size * unit * 0.352F; // half of SF's cap height
	}
}
