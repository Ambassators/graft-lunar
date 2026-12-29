package dev.graft.legacy;

import org.lwjgl.opengl.ContextAttribs;
import org.lwjgl.opengl.DisplayMode;
import org.lwjgl.opengl.Drawable;
import org.lwjgl.opengl.PixelFormat;

import java.nio.ByteBuffer;

/**
 * org.lwjgl.opengl.Display, reimplemented on Graft's own window (a CAMetalLayer view, see graft.m). No OpenGL
 * context is ever created. Calls are redirected here by {@link GlTransformer}.
 */
public final class Win {
	/** Always false: guards the original LWJGL call sites kept for Lunar Client's mixins (see GlTransformer.LUNAR). */
	public static boolean lunarNever;

	private static final boolean BENCH = Boolean.getBoolean("graft.bench");
	private static final int[] size = new int[4], events = new int[8 * 1024];
	private static int width = 854, height = 480;
	private static boolean created, resized, resizePending, resizeAsked, fullscreen;
	private static boolean focused;
	private static String title = "Minecraft";
	private static DisplayMode mode;
	private static long nextFrame;

	public static void create() {
		if (created) {
			return;
		}
		Objc.initAppKit();
		MGL.setLayer(Objc.winCreate(width, height, title, !BENCH)); // dev benchmarks never take focus
		created = true;
		quitHook();
		pump();
	}

	private static volatile boolean quitAsked;

	/**
	 * lunar-quit: a quit request (Cmd+Q, the menu, the Dock) becomes a close request the game acts on from its own
	 * thread; see native/graftpt.m for the deadlock it ended in. AWT handles quit if the native hook is unavailable.
	 */
	private static void quitHook() {
		if (BENCH || Pt.quitHook()) {
			return;
		}
		try {
			Class<?> handler = Class.forName("java.awt.desktop.QuitHandler");
			final java.lang.reflect.Method cancel = Class.forName("java.awt.desktop.QuitResponse").getMethod("cancelQuit");
			Object proxy = java.lang.reflect.Proxy.newProxyInstance(Win.class.getClassLoader(), new Class<?>[] {handler},
					(self, method, args) -> {
						if ("handleQuitRequestWith".equals(method.getName())) {
							quitAsked = true;
							cancel.invoke(args[1]);
							return null;
						}
						return "equals".equals(method.getName()) ? (Object)(self == args[0])
								: "hashCode".equals(method.getName()) ? (Object)System.identityHashCode(self) : "Graft quit handler";
					});
			Class<?> desktop = Class.forName("java.awt.Desktop");
			desktop.getMethod("setQuitHandler", handler).invoke(desktop.getMethod("getDesktop").invoke(null), proxy);
		} catch (Throwable t) {
			MGL.LOG.warn("Graft: no quit handler, Cmd+Q may hang the game: {}", t.toString());
		}
	}

	public static void create(PixelFormat format) {
		create();
	}

	public static void create(PixelFormat format, ContextAttribs attribs) {
		create();
	}

	public static void destroy() {
		if (created) {
			Objc.winDestroy();
			created = false;
		}
	}

	public static boolean isCreated() {
		return created;
	}

	public static void update() {
		MGL.present();
		pump();
		// lunar-retina: wasResized() stays true from the update() after a size change until the game has asked and
		// the next update() has run. The flag used to be recomputed by every pump, and answering only for the time
		// since the previous update() (as LWJGL does) was not enough either: with retina=true the window is created at
		// twice the size the game was told, the loading screen's own updates used the flag up, the game never heard
		// of the size and drew into a quarter of the window until the window was resized by hand.
		if (resizePending) {
			resized = true;
			resizeAsked = false;
			resizePending = false;
		} else if (resizeAsked) {
			resized = false;
		}
	}

	public static void processMessages() {
		pump();
	}

	/** Moves native input events to {@link Keys}/{@link Mice} and picks up window size changes. */
	static void pump() {
		if (!created) {
			return;
		}
		pumpInput();
		// Drain the old window's events before releasing any input that AppKit may never deliver an up for.
		boolean active = Objc.winActive();
		if (focused && !active) {
			Keys.focusLost();
			Mice.focusLost();
		}
		focused = active;
		Objc.winSize(size);
		int scale = MGL.pixelScale(); // lunar-retina: the native window size is in points
		int w = size[0] * scale, h = size[1] * scale;
		if ((w != width || h != height) && w > 0 && h > 0) {
			resizePending = true;
			MGL.gridReset(); // lunar-pace: another size is another frame cost; start the frame grid afresh
		}
		if (w > 0 && h > 0) {
			width = w;
			height = h;
		}
	}

	static void pumpInput() {
		if (!created) {
			return;
		}
		int n;
		while ((n = Objc.pollEvents(events)) > 0) {
			for (int i = 0; i < n; i++) {
				int o = i * 8;
				if (events[o] == 1) {
					Keys.event(events[o + 1], events[o + 2] != 0, (char)events[o + 3], events[o + 4] != 0);
				} else {
					Mice.event(events[o], events[o + 1], events[o + 2] != 0, events[o + 3], events[o + 4], events[o + 5], events[o + 6]);
				}
			}
			if (n < events.length / 8) {
				break;
			}
		}
	}

	public static int getWidth() {
		return width;
	}

	public static int getHeight() {
		return height;
	}

	public static boolean wasResized() {
		resizeAsked = true; // lunar-retina: see update()
		return resized;
	}

	public static boolean isActive() {
		return created && Objc.winActive();
	}

	public static boolean isVisible() {
		return created;
	}

	public static boolean isCloseRequested() {
		return created && (Objc.winCloseRequested() || quitAsked || Pt.quitAsked());
	}

	public static DisplayMode getDesktopDisplayMode() {
		Objc.winSize(size);
		// lunar-retina: in real pixels with retina=true, like the window's own size. OptiFine offers GUI scales up to
		// what the largest display mode holds (width / 320, height / 240): told the screen in points it stopped at 4x
		// on an 1800x1169 screen, while the game drew 3600x2200 where Large (3x) is tiny and Auto is 9x.
		int scale = MGL.pixelScale();
		return new DisplayMode(Math.max(1, size[2] * scale), Math.max(1, size[3] * scale));
	}

	public static DisplayMode[] getAvailableDisplayModes() {
		return new DisplayMode[] {getDesktopDisplayMode()};
	}

	public static DisplayMode getDisplayMode() {
		return mode != null ? mode : new DisplayMode(width, height);
	}

	public static void setDisplayMode(DisplayMode m) {
		mode = m;
		if (!created) {
			width = m.getWidth();
			height = m.getHeight();
		}
	}

	public static void setFullscreen(boolean f) {
		fullscreen = f;
		if (created) {
			Objc.winSetFullscreen(f);
			// On the way out the game goes back to the size it was started with (1280x720) and waits to hear of another. The
			// window can come back at the size pump() saw last, and then nothing told it: it drew into a corner of the window.
			resizePending = true;
		}
	}

	public static boolean isFullscreen() {
		return fullscreen;
	}

	public static void setResizable(boolean r) {
		if (created) {
			Objc.winSetResizable(r);
		}
	}

	public static void setTitle(String t) {
		title = t;
		if (created) {
			Objc.winSetTitle(t);
		}
	}

	public static int setIcon(ByteBuffer[] icons) {
		return 0;
	}

	public static void setVSyncEnabled(boolean enabled) {
		MGL.setVSync(enabled);
	}

	/** Display.sync: sleeps so frames are at most 1/fps apart. */
	public static void sync(int fps) {
		if (fps <= 0) {
			return;
		}
		if (MGL.paceLimiter(fps)) { // lunar-perf: a limit just above the refresh rate waits on the display's clock instead
			nextFrame = 0;
			return;
		}
		long frame = 1_000_000_000L / fps, now = System.nanoTime();
		if (nextFrame == 0 || now - nextFrame > frame) {
			nextFrame = now;
		}
		while (nextFrame - System.nanoTime() > 1_500_000L) {
			try {
				Thread.sleep(1);
			} catch (InterruptedException e) {
				break;
			}
		}
		while (nextFrame - System.nanoTime() > 0) {
			Thread.yield();
		}
		nextFrame += frame;
		MGL.paceSynced(now); // lunar-pace: the frame's work starts here
	}

	/** Display.getDrawable: there is no GL drawable (only Forge's splash screen asks, and it is kept off). */
	public static Drawable getDrawable() {
		return null;
	}

	/** SplashProgress reads its "enabled" setting through this: the splash renders with GL on its own thread. */
	public static boolean splashBool(String name, boolean def) {
		return !name.equals("enabled") && def;
	}

	private Win() {
	}
}
