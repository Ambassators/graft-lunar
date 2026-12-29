package dev.graft.legacy;

import dev.graft.legacy.Glass.Font;
import dev.graft.legacy.SettingsScreen.Option;
import java.util.Collections;
import java.util.List;

/**
 * The settings as tiles of glass over the blurred game, after macOS's Control Center: a bar with three categories and Done,
 * under it a tile per option of the chosen one, and the description of the option under the mouse at the bottom. Knows nothing of the game's classes;
 * {@link SettingsScreen} hands it the mouse in pixels. Sizes are in points, a point being half a GUI unit (so the text is
 * about as tall as the game's), and at least a pixel. What does not fit scrolls.
 */
final class SettingsPanel {
	private static final int WHITE = 0xFFFFFF, BLACK = 0x101114, GREEN = 0x1FA85A;
	private static final float GAP = 12F, TILE = 66F, BAR = 42F, SIDE = 16F, KNOB = 30F; // SIDE: from a tile's edge to what is in it
	private static final String[] TABS = {"Picture", "Pacing", "Advanced"};
	private static final Option[][] PAGES = {
		{Option.RENDER_SCALE, Option.RETINA, Option.BLEND},
		{Option.LOW_LATENCY, Option.LOW_LATENCY_BATTERY, Option.SKIP, Option.LATE, Option.GRID, Option.GRID_MAX, Option.DISPLAY_SYNC},
		{Option.LOCK, Option.ASYNC, Option.GPU_PACING, Option.PRIORITY},
	};

	private static int page; // the category stays chosen while the game runs
	static long time; // tests: the clock in ns, 0 = the real one

	/** A value on its way to where it belongs, with a little overshoot. */
	private static final class Spring {
		float at, speed;
		boolean set;

		void to(float target, float dt) {
			if (!set) {
				set = true;
				at = target;
			}
			while (dt > 0F) { // in steps short enough to be the same at 100 and at 1000 fps
				float step = Math.min(dt, 0.002F);
				speed += ((target - at) * 520F - speed * 36F) * step;
				at += speed * step;
				dt -= step;
			}
			if (Math.abs(target - at) < 0.0005F && Math.abs(speed) < 0.01F) {
				at = target;
				speed = 0F;
			}
		}
	}

	private static final class Tile {
		final Option option; // null = Done and the bar
		final String icon, icon2; // a switch's symbol; those at the two ends of a slider
		final Spring knob = new Spring();
		float hover, held, x, y, w, h; // x and y from the corner of the view, unscrolled

		Tile(Option option) {
			this.option = option;
			String a = "checkmark", b = null;
			if (option != null) {
				switch (option) {
					case RENDER_SCALE: a = "square.grid.2x2.fill"; b = "square.grid.4x3.fill"; break;
					case GRID_MAX: a = "tortoise.fill"; b = "hare.fill"; break;
					case RETINA: a = "sparkles"; break;
					case BLEND: a = "square.3.layers.3d"; break;
					case LOW_LATENCY: a = "cursorarrow.motionlines"; break;
					case LOW_LATENCY_BATTERY: a = "battery.100"; break;
					case SKIP: a = "eye.slash.fill"; break;
					case LATE: a = "timer"; break;
					case DISPLAY_SYNC: a = "display"; break;
					case ASYNC: a = "arrow.triangle.branch"; break;
					case LOCK: a = "lock.fill"; break;
					case GPU_PACING: a = "cpu"; break;
					case PRIORITY: a = "bolt.fill"; break;
					default: a = null;
				}
			}
			icon = a;
			icon2 = b;
		}

		boolean segments() {
			return option == Option.GRID;
		}

		boolean slider() {
			return option != null && option.slider();
		}

		/** Takes the whole width. */
		boolean full() {
			return option == Option.RENDER_SCALE || option == Option.GRID;
		}
	}

	private final Tile[][] pages = new Tile[PAGES.length][];
	private final Tile bar = new Tile(null), exit = new Tile(null);
	private final float[] pageAlpha = new float[PAGES.length], side = new float[PAGES.length], gridH = new float[PAGES.length];
	private final Runnable done, sound;
	private float scroll, scrollTo, scrollShown, blurred = 1F, aboutAlpha, rested;
	private long last, opened;
	private Tile held, about; // about: whose description is shown
	private float grab;
	// the layout of the last frame, for clicks between two frames
	private boolean ready;
	private float u = 1F, x, y, w, barY, viewY, viewH, headH, aboutY, aboutH;
	private float laidW, laidU, laidH;
	private List<String> aboutLines = Collections.emptyList();

	SettingsPanel(Runnable done, Runnable sound) {
		this.done = done;
		this.sound = sound;
		for (int i = 0; i < pages.length; i++) {
			pages[i] = new Tile[PAGES[i].length];
			for (int k = 0; k < pages[i].length; k++) {
				pages[i][k] = new Tile(PAGES[i][k]);
			}
			pageAlpha[i] = i == page ? 1F : 0F;
		}
	}

	private static float towards(float at, float target, float rate, float dt) {
		float r = target + (at - target) * (float)Math.exp(-rate * dt);
		return Math.abs(r - target) < 0.002F ? target : r;
	}

	private static float clamp(float v, float lo, float hi) {
		return Math.max(lo, Math.min(hi, v));
	}

	private static float px(float v) {
		return Math.round(v);
	}

	// ---------------------------------------------------------------- layout

	private void layout(int width, int height, float guiScale) {
		int dense = MGL.pixelScale(); // text never gets smaller than on a point of the display
		u = clamp(guiScale / 2F, dense, Math.max(dense, Math.min(width / 460F, height / 400F)));
		u = Math.min(Math.min(u, Math.max(width / 300F, 1F)), 4.5F);
		Glass.unit(u);
		boolean low = height / u < 300F;
		float margin = px((height / u < 400F ? 6F : 12F) * u), room = width - 2 * margin, gap = px(GAP * u);
		int columns = room >= 400F * u ? 2 : 1;
		w = px(Math.min(room, (columns == 2 ? 560F : 340F) * u));
		x = px((width - w) / 2F);
		headH = low ? 0F : px(30F * u);
		aboutH = px((w >= 540F * u ? 34F : 50F) * u);
		if (laidW != w || laidU != u || laidH != height) {
			laidW = w;
			laidU = u;
			laidH = height;
			about = null;
			float cell = px((w - gap * (columns - 1)) / columns), h = px(TILE * u);
			for (int i = 0; i < pages.length; i++) {
				float top = 0F;
				int column = 0;
				for (Tile t : pages[i]) {
					if (column == columns || column > 0 && t.full()) {
						column = 0;
						top += h + gap;
					}
					t.x = column * (cell + gap);
					t.y = top;
					t.w = t.full() || column == columns - 1 ? w - t.x : cell;
					t.h = h;
					column = t.full() ? columns : column + 1;
				}
				gridH[i] = top + h;
			}
			bar.h = exit.h = px(BAR * u);
			exit.w = px((columns == 2 ? 112F : 82F) * u);
			exit.x = w - exit.w;
			bar.w = exit.x - px((columns == 2 ? 12F : 8F) * u);
		}
		float above = (headH > 0F ? headH + gap : 0F) + bar.h + gap, below = gap + aboutH, all = height - 2 * margin, tallest = 0F;
		for (float h : gridH) {
			tallest = Math.max(tallest, h);
		}
		// The top is that of the tallest page, so the bar stays under the mouse when the page changes.
		y = px((height - above - Math.min(tallest, all - above - below) - below) / 2F);
		barY = y + (headH > 0F ? headH + gap : 0F);
		viewY = y + above;
		viewH = Math.min(gridH[page], all - above - below);
		aboutY = viewY + viewH + gap;
		scrollTo = clamp(scrollTo, 0F, scrollMax());
	}

	private float scrollMax() {
		return Math.max(0F, gridH[page] - viewH);
	}

	private float controlY(Tile t) { // middle of a slider or of the segments, from the top of the tile
		return px((t.segments() ? 44F : 45F) * u);
	}

	/** Where the track of a slider or the segments begin and how wide they are, in pixels of the screen. */
	private float trackX(Tile t) {
		return x + t.x + px((t.segments() ? 8F : SIDE + 28F) * u);
	}

	private float trackW(Tile t) {
		return t.w - 2 * px((t.segments() ? 8F : SIDE + 28F) * u);
	}

	// ---------------------------------------------------------------- drawing

	/** Mouse in pixels from the top left; guiWidth = the screen's width in GUI units. False = no picture to draw on. */
	boolean draw(float mx, float my, int guiWidth) {
		if (!Glass.begin()) {
			return false;
		}
		layout(Glass.width, Glass.height, Glass.width / (float)Math.max(1, guiWidth));
		long now = time != 0L ? time : System.nanoTime();
		float dt = last == 0L ? 0F : clamp((now - last) / 1e9F, 0F, 0.1F);
		last = now;
		drag(mx);
		scroll = towards(scroll, scrollTo, 22F, dt);
		scrollShown = towards(scrollShown, scrollMax() > 0F ? 1F : 0F, 12F, dt);
		// While the resolution is being chosen the game shows itself as it is.
		blurred = towards(blurred, held != null && held.option == Option.RENDER_SCALE ? 0F : 1F, 14F, dt);

		Glass.behind(0.10F, blurred);
		Glass.lensArea(x, barY, w, viewY + viewH - barY);
		if (headH > 0F) {
			String title = "Graft Settings";
			float wide = px(Glass.textWidth(title, Font.HEAD) + 54F * u), left = px(x + (w - wide) / 2F), mid = y + headH / 2F;
			Glass.tile(left, y, wide, headH, headH, 2F, 0F, 0, 0F, 1F);
			Glass.icon("slider.horizontal.3", Font.SMALL, left + 22F * u, mid, WHITE, 1F);
			Glass.text(title, Font.HEAD, left + 38F * u, Glass.baseline(Font.HEAD, mid), WHITE, 1F);
		}
		bar(mx, my, dt);
		boolean inView = my >= viewY && my < viewY + viewH;
		Tile under = null;
		for (int i = 0; i < pages.length; i++) {
			float others = 0F; // the page before goes first: two of them on top of each other are a mess
			for (int k = 0; k < pages.length; k++) {
				others += k == i ? 0F : pageAlpha[k];
			}
			pageAlpha[i] = towards(pageAlpha[i], i != page ? 0F : others < 0.12F ? 1F : pageAlpha[i], i == page ? 16F : 45F, dt);
			if (scrollMax() > 0F) {
				Glass.clip(0F, viewY, Glass.width, viewH);
			}
			float up = i == page ? px(scroll) : 0F, aside = px((1F - pageAlpha[i]) * 22F * u * side[i]);
			Glass.fade(pageAlpha[i]);
			for (Tile t : pages[i]) {
				float top = viewY + t.y - up;
				boolean over = i == page && inView && over(mx, my, x + t.x, top, t.w, t.h);
				under = over ? t : under;
				t.hover = towards(t.hover, held == t || held == null && over ? 1F : 0F, 18F, dt);
				t.held = towards(t.held, held == t ? 1F : 0F, held == t ? 30F : 12F, dt);
				if (pageAlpha[i] > 0F && top < viewY + viewH && top + t.h > viewY) {
					tile(t, x + t.x + aside, top, mx, dt);
				} else {
					t.knob.to(place(t), 0.1F);
				}
			}
			Glass.fade(1F);
		}
		Glass.noClip();
		if (scrollShown > 0F && scrollMax() > 0F) {
			float h = Math.max(24F * u, viewH * viewH / gridH[page]), at = scroll / scrollMax() * (viewH - h);
			Glass.shape(Math.min(x + w + 1.5F * u, Glass.width - 4F * u), viewY + at, 3F * u, h, 2F * u, WHITE, 0.45F * scrollShown, 0F, 0F);
		}
		about(held != null ? held : under, dt);
		if (opened == 0L) {
			opened = now;
		}
		float open = clamp((now - opened) / 0.28e9F, 0F, 1F), rest = (1F - open) * (1F - open) * (1F - open);
		Glass.end(1F - rest, 1F + 0.05F * rest, scrollMax() > 0F ? 8F * u : 0F);
		ready = true;
		return true;
	}

	/** The categories, with a pill of glass on the chosen one, and Done. */
	private void bar(float mx, float my, float dt) {
		boolean over = over(mx, my, x + exit.x, barY, exit.w, exit.h);
		exit.hover = towards(exit.hover, held == exit || held == null && over ? 1F : 0F, 18F, dt);
		exit.held = towards(exit.held, held == exit ? 1F : 0F, held == exit ? 30F : 12F, dt);
		bar.held = towards(bar.held, held == bar ? 1F : 0F, 20F, dt);
		bar.knob.to(page, dt);
		float mid = barY + bar.h / 2F, in = px(2F * u), swell = -1.5F * u * exit.held;
		Glass.tile(x, barY, bar.w, bar.h, bar.h, 2F, 0F, 0, 0F, 1F);
		segments(bar.knob, bar.held, x + in, barY + in, bar.w - 2 * in, bar.h - 2 * in, TABS);
		Glass.tile(x + exit.x - swell, barY - swell, exit.w + 2 * swell, exit.h + 2 * swell, exit.h, 2F, exit.hover, WHITE, 0.94F - 0.10F * exit.held, 1F);
		float tw = Glass.textWidth("Done", Font.HEAD), at = x + exit.x + (exit.w - tw - 21F * u) / 2F;
		Glass.icon(exit.icon, Font.SMALL, at + 6F * u, mid, BLACK, 1F);
		Glass.text("Done", Font.HEAD, at + 21F * u, Glass.baseline(Font.HEAD, mid), BLACK, 1F);
	}

	/** The description of the tile the mouse is on. It waits a moment, and stays while the mouse crosses a gap. */
	private void about(Tile now, float dt) {
		boolean wanted = now != null && now.option != null;
		rested = now == about && wanted ? 0F : rested + dt;
		boolean same = now == about && wanted;
		if (!same && rested > (wanted ? 0.06F : 0.35F)) {
			aboutAlpha = towards(aboutAlpha, 0F, 30F, dt);
			if (aboutAlpha < 0.05F) {
				aboutAlpha = 0F;
				about = wanted ? now : null;
				aboutLines = wanted ? Glass.wrap(now.option.about, Font.BODY, Math.min(w - 40F * u, 2000F)) : Collections.<String>emptyList();
			}
		} else if (same) {
			aboutAlpha = towards(aboutAlpha, 1F, 16F, dt);
		}
		if (about == null || aboutAlpha <= 0F) {
			return;
		}
		float wide = 0F, line = px(16F * u);
		for (String s : aboutLines) {
			wide = Math.max(wide, Glass.textWidth(s, Font.BODY));
		}
		wide = px(wide + 36F * u);
		float h = px(18F * u) + line * aboutLines.size(), left = px(x + (w - wide) / 2F), top = aboutY;
		h = Math.min(h, aboutH);
		Glass.tile(left, top, wide, h, 17F * u, 2F, 0F, 0, 0F, aboutAlpha);
		float mid = top + h / 2F - line * (aboutLines.size() - 1) / 2F;
		for (String s : aboutLines) {
			Glass.text(s, Font.BODY, left + (wide - Glass.textWidth(s, Font.BODY)) / 2F, Glass.baseline(Font.BODY, mid), WHITE, aboutAlpha);
			mid += line;
		}
	}

	private static boolean over(float mx, float my, float x, float y, float w, float h) {
		return mx >= x && my >= y && mx < x + w && my < y + h;
	}

	/** Where an option's knob belongs: 0 to 1, for segments the number of the segment. */
	private static float place(Tile t) {
		int now = t.option.now();
		return t.slider() ? now / (t.option.values.length - 1F) : now;
	}

	private void tile(Tile t, float left, float top, float mx, float dt) {
		float swell = t.slider() || t.segments() ? 0F : -1.5F * u * t.held, mid = top + t.h / 2F;
		boolean wide = t.slider() || t.segments();
		Glass.tile(left - swell, top - swell, t.w + 2 * swell, t.h + 2 * swell, wide ? 25F * u : t.h, wide ? 2.35F : 2F, wide ? 0.4F * t.hover : t.hover,
			WHITE, 0F, 1F);
		if (!wide) {
			t.knob.to(place(t), dt);
			float on = clamp(t.knob.at, 0F, 1F), size = px(40F * u), in = px((t.h - size) / 2F), grow = (t.knob.at - clamp(t.knob.at, 0F, 1F)) * 14F * u - t.held * u;
			float cx = left + in + size / 2F, text = left + in + size + 10F * u;
			Glass.shape(left + in - grow, top + in - grow, size + 2 * grow, size + 2 * grow, size, WHITE, 0.20F + 0.80F * on, 0F, 0F);
			Glass.icon(t.icon, Font.ICON, cx, mid, WHITE, 1F - on);
			Glass.icon(t.icon, Font.ICON, cx, mid, GREEN, on);
			Glass.text(t.option.title, Font.HEAD, text, Glass.baseline(Font.HEAD, mid - 8.5F * u), WHITE, 1F);
			Glass.text(t.option.now() == 1 ? "On" : "Off", Font.BODY, text, Glass.baseline(Font.BODY, mid + 8.5F * u), WHITE, 0.92F);
			return;
		}
		float line = Glass.baseline(Font.HEAD, top + px((t.segments() ? 16F : 21F) * u)), from = left - x - t.x + trackX(t), over = trackW(t), at = top + controlY(t);
		Glass.text(t.option.title, Font.HEAD, left + SIDE * u, line, WHITE, 1F);
		if (t.segments()) {
			t.knob.to(place(t), dt);
			Glass.shape(from, at - px(14F * u), over, px(28F * u), px(28F * u), WHITE, 0.10F, 0F, 0.10F);
			segments(t.knob, t.held, from, at - px(14F * u), over, px(28F * u), labels(t.option));
			return;
		}
		String value = t.option.value();
		Glass.text(value, Font.VALUE, left + t.w - SIDE * u - Glass.textWidth(value, Font.VALUE), line, WHITE, 1F);
		t.knob.to(held == t ? clamp(place(t, mx), 0F, 1F) : place(t), dt);
		Glass.icon(t.icon, Font.SMALL, left + (SIDE + 8F) * u, at, WHITE, 1F);
		Glass.icon(t.icon2, Font.SMALL, left + t.w - (SIDE + 8F) * u, at, WHITE, 1F);
		float th = px(5F * u), part = clamp(t.knob.at, 0F, 1F), kw = KNOB * u, kh = 20F * u, centre = from + kw / 2F + part * (over - kw);
		Glass.shape(from, at - th / 2F, over, th, th, WHITE, 0.24F, 0F, 0F);
		Glass.shape(from, at - th / 2F, Math.max(th, part * over), th, th, WHITE, 1F, 0F, 0F);
		if (t.hover > 0F) { // the knob only comes out for the mouse
			float big = t.held * 3.5F * u - (1F - t.hover) * 5F * u, pull = clamp(Math.abs(t.knob.speed) * 1.2F, 0F, 1F) * 5F * u;
			Glass.lens(centre - kw / 2F - big - pull, at - kh / 2F - big + pull * 0.2F, kw + 2 * (big + pull), kh + 2 * big - pull * 0.4F, t.held * 0.94F, t.held, 0.06F, t.hover);
		}
	}

	private String[] gridLabels;

	private String[] labels(Option option) {
		if (gridLabels == null) {
			gridLabels = new String[option.values.length];
			for (int i = 0; i < gridLabels.length; i++) {
				gridLabels[i] = option.value(i);
			}
		}
		return gridLabels;
	}

	/** Left edges of the labels' places, and the right end: all as wide as each other if the labels fit, or by their width. */
	private float[] places(float w, String[] labels) {
		int n = labels.length;
		float[] r = new float[n + 1];
		float sum = 0F, widest = 0F;
		for (String l : labels) {
			float t = Glass.textWidth(l, Font.LABEL);
			sum += t;
			widest = Math.max(widest, t);
		}
		boolean even = widest + 14F * u <= w / n;
		for (int i = 0; i < n; i++) {
			r[i + 1] = r[i] + (even ? w / n : Glass.textWidth(labels[i], Font.LABEL) + (w - sum) / n);
		}
		return r;
	}

	private static int placeAt(float[] places, float x) {
		int i = 0;
		while (i < places.length - 2 && x >= places[i + 1]) {
			i++;
		}
		return i;
	}

	/** A pill of glass on a row of labels. */
	private void segments(Spring knob, float held, float x, float y, float w, float h, String[] labels) {
		float at = knob.at, speed = knob.speed;
		float[] to = places(w, labels);
		float in = px(2.5F * u);
		for (int i = 0; i < labels.length; i++) {
			float tw = Glass.textWidth(labels[i], Font.LABEL);
			Glass.text(labels[i], Font.LABEL, x + (to[i] + to[i + 1] - tw) / 2F, Glass.baseline(Font.LABEL, y + h / 2F), WHITE, 1F);
		}
		float moving = Math.max(clamp(Math.abs(speed) / 5F, 0F, 1F), held), big = moving * 2.5F * u, wide = clamp(Math.abs(speed) / 5F, 0F, 1F) * 6F * u;
		int low = (int)clamp(at, 0F, labels.length - 2F);
		float part = clamp(at - low, -0.06F, 1.06F), from = to[low] + (to[low + 1] - to[low]) * part, end = to[low + 1] + (to[low + 2] - to[low + 1]) * part;
		Glass.lens(x + from + in - big - wide, y + in - big, end - from - 2 * in + 2 * (big + wide), h - 2 * in + 2 * big, 1F, moving, 0.24F * (1F - 0.6F * moving), 1F);
	}

	// ---------------------------------------------------------------- input

	/** Where the mouse puts a slider's knob: 0 to 1, or past the ends. */
	private float place(Tile t, float mx) {
		float kw = KNOB * u;
		return (mx - grab - trackX(t) - kw / 2F) / (trackW(t) - kw);
	}

	private void drag(float mx) {
		Tile t = held;
		if (t == bar) {
			choose(placeAt(places(bar.w, TABS), mx - x));
		} else if (t != null && t.segments()) {
			t.option.set(placeAt(places(trackW(t), labels(t.option)), mx - trackX(t)));
		} else if (t != null && t.slider()) {
			t.option.set(Math.round(clamp(place(t, mx), 0F, 1F) * (t.option.values.length - 1)));
		}
	}

	private void choose(int i) {
		if (i != page) {
			side[i] = Math.signum(i - page); // comes in from the side its name is on, the page before leaves to the other
			side[page] = -side[i];
			page = i;
			scroll = scrollTo = 0F;
		}
	}

	void click(float mx, float my) {
		if (!ready) {
			return;
		}
		grab = 0F;
		if (over(mx, my, x, barY, bar.w, bar.h)) {
			held = bar;
			sound.run();
			drag(mx);
			return;
		} else if (over(mx, my, x + exit.x, barY, exit.w, exit.h)) {
			held = exit;
			sound.run();
			done.run();
			return;
		} else if (my < viewY || my >= viewY + viewH) {
			return;
		}
		for (Tile t : pages[page]) {
			float top = viewY + t.y - px(scroll);
			if (!over(mx, my, x + t.x, top, t.w, t.h)) {
				continue;
			}
			if (!t.slider() && !t.segments()) { // the whole tile switches
				held = t;
				t.option.set(1 - t.option.now());
				sound.run();
			} else if (Math.abs(my - top - controlY(t)) <= 16F * u) {
				held = t;
				if (t.slider()) {
					float off = (place(t, mx) - t.knob.at) * (trackW(t) - KNOB * u);
					grab = Math.abs(off) <= KNOB / 2F * u ? off : 0F; // held where it was taken, it does not jump
				}
				sound.run();
				drag(mx);
			}
			return;
		}
	}

	void release() {
		held = null;
	}

	/** Mouse wheel, 120 per notch. */
	void wheel(int turn) {
		scrollTo = clamp(scrollTo - turn / 120F * 48F * u, 0F, ready ? scrollMax() : 0F);
	}

	/** Arrow keys: left and right change the category, up and down scroll. */
	void key(int code) {
		if (code == 203 || code == 205) {
			choose((int)clamp(page + (code == 203 ? -1 : 1), 0F, TABS.length - 1F));
		} else if (code == 200 || code == 208) {
			wheel(code == 200 ? 120 : -120);
		}
	}
}
