package dev.graft.legacy;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.renderer.GlStateManager;

/**
 * Everything in config/graft.properties: "Graft Settings..." next to Done in Video Settings. Each change is written to the
 * file and applies at once. The bridge agent calls {@link #addTo} at the end of GuiVideoSettings' initGui
 * (graft.bridge.settingsButton). The screen is drawn by {@link SettingsPanel}; if that fails (a shader that does not
 * compile, no system font) it is the same options as plain buttons.
 */
public final class SettingsScreen extends GuiScreen {
	private static final int OPEN = 19790, FIRST = 19791, DONE = 200;

	/** One setting: the key in the file, its values in the file and on the button. */
	enum Option {
		RENDER_SCALE("renderScale", "Render Scale", "Resolution of the world, upscaled with MetalFX. Lower is faster but softer.",
			"50", "55", "60", "65", "70", "75", "80", "85", "90", "95", "100"),
		RETINA("retina", "Retina", "Full Retina resolution. Sharper, but four times the pixels for the GPU.",
			"false", "true"),
		BLEND("frameBlend", "Frame Blending", "Blends the frames between two display refreshes, like motion blur. Not with VSync.",
			"false", "true"),
		GRID("frameGrid", "Frame Pacing", "Spaces frames evenly over each refresh. Auto finds how many fit, Off leaves them uneven.",
			"off", "auto", "2", "3", "4", "5", "6", "7", "8"),
		LOW_LATENCY("vsyncBeat", "Low Latency", "With VSync: starts each frame as late as it can, so the mouse shows sooner. Uses more CPU.",
			"false", "true"),
		LOW_LATENCY_BATTERY("vsyncBeatBattery", "Latency on Battery", "Keeps Low Latency on while the computer runs on its battery.",
			"false", "true"),
		SKIP("skipUnseen", "Skip Unseen", "The GPU leaves out frames your display has no time to show. Needs Present Thread.",
			"false", "true"),
		LATE("lateDraw", "Draw Late", "One frame per refresh, started as late as it can. Least work for the GPU. FPS reads your refresh rate.",
			"false", "true"),
		GRID_MAX("frameGridMax", "Auto Pacing Max", "The most frames per display refresh that automatic Frame Pacing goes up to.",
			"1", "2", "3", "4", "5", "6", "7", "8"),
		DISPLAY_SYNC("presentSync", "Display Sync", "Changes the picture only between refreshes, so it does not tear. Does not limit FPS.",
			"false", "true"),
		ASYNC("asyncPresent", "Present Thread", "Hands frames to the display on its own thread, so the game does not wait for it.",
			"false", "true"),
		LOCK("displayLock", "Refresh Lock", "With Max Framerate just above the refresh rate, every refresh gets exactly one frame.",
			"false", "true"),
		GPU_PACING("gpuPacing", "GPU Pacing", "Counts the time the GPU needs when choosing which frame makes the next refresh.",
			"false", "true"),
		PRIORITY("renderPriority", "Thread Priority", "Runs the render thread at a higher priority. Can help while other apps are busy.",
			"false", "true");

		final String key, title, about;
		final String[] values;

		Option(String key, String title, String about, String... values) {
			this.key = key;
			this.title = title;
			this.about = about;
			this.values = values;
		}

		boolean slider() {
			return this == RENDER_SCALE || this == GRID_MAX;
		}

		/** What is in force now, as a place in {@link #values}. */
		int now() {
			switch (this) {
				case RENDER_SCALE:
					return Math.max(0, Math.min(10, Math.round((Scale.renderScale - 50) / 5F)));
				case GRID:
					return MGL.gridMode; // 0 = off, 1 = auto, 2 to 8
				case GRID_MAX:
					return MGL.gridMax - 1;
				case RETINA:
					return MGL.retinaOn ? 1 : 0;
				case BLEND:
					return MGL.blendOn ? 1 : 0;
				case LOW_LATENCY:
					return MGL.beatOn ? 1 : 0;
				case LOW_LATENCY_BATTERY:
					return MGL.beatBattery ? 1 : 0;
				case SKIP:
					return MGL.skipOn ? 1 : 0;
				case LATE:
					return MGL.lateOn ? 1 : 0;
				case DISPLAY_SYNC:
					return MGL.paceDispSync ? 1 : 0;
				case ASYNC:
					return MGL.paceAsync ? 1 : 0;
				case LOCK:
					return MGL.paceLock ? 1 : 0;
				case GPU_PACING:
					return MGL.paceGpu ? 1 : 0;
				default:
					return MGL.prioOn ? 1 : 0;
			}
		}

		void set(int value) {
			if (value == now()) {
				return;
			}
			if (this == RENDER_SCALE) {
				Scale.set(Integer.parseInt(values[value])); // writes the file itself
			} else {
				save(key, values[value]);
			}
		}

		String value() {
			return value(now());
		}

		String value(int place) {
			String v = values[place];
			switch (this) {
				case RENDER_SCALE:
					return v.equals("100") ? "Native" : v + "%";
				case GRID:
				case GRID_MAX:
					return v.length() == 1 ? v + "x" : v.substring(0, 1).toUpperCase(Locale.ROOT) + v.substring(1);
				default:
					return v.equals("true") ? "ON" : "OFF";
			}
		}

		/** For the plain buttons. */
		String text() {
			return title + ": " + value();
		}
	}

	/** Changes one line of graft.properties and has the renderer read it now rather than within the next second. */
	static void save(String key, String value) {
		File file = MGL.configFile();
		if (file == null) {
			MGL.LOG.warn("Graft: no graft.properties to save " + key + " to");
			return;
		}
		try {
			Properties p = new Properties();
			if (file.exists()) {
				try (FileReader r = new FileReader(file)) {
					p.load(r);
				}
			}
			p.setProperty(key, value);
			file.getParentFile().mkdirs();
			File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
			try (FileWriter w = new FileWriter(tmp)) {
				p.store(w, "Graft: Video Settings > Graft Settings in the game shows and changes all of these");
			}
			Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			MGL.configChanged();
		} catch (IOException | RuntimeException e) { // RuntimeException: a file Properties cannot parse is left as it is
			MGL.LOG.warn("Graft: could not save " + key + " to " + file, e);
		}
	}

	/** Called at the end of GuiVideoSettings.initGui: Done moves to the right half of its row, the button takes the left. */
	public static void addTo(Object screen, List<Object> buttons) {
		for (Object o : buttons) {
			if (o instanceof GuiButton && ((GuiButton)o).field_146127_k == OPEN) {
				return;
			}
		}
		for (int i = 0; i < buttons.size(); i++) {
			GuiButton done = buttons.get(i) instanceof GuiButton ? (GuiButton)buttons.get(i) : null;
			if (done == null || done.field_146127_k != DONE) {
				continue;
			}
			// A new Done: the width field is only public where Forge made it so.
			int middle = done.field_146128_h + done.func_146117_b() / 2;
			buttons.set(i, new GuiButton(DONE, middle + 5, done.field_146129_i, 150, 20, done.field_146126_j));
			buttons.add(new OpenButton((GuiScreen)screen, middle - 155, done.field_146129_i));
			return;
		}
	}

	private static final class OpenButton extends GuiButton {
		private final GuiScreen from;

		OpenButton(GuiScreen from, int x, int y) {
			super(OPEN, x, y, 150, 20, "Graft Settings...");
			this.from = from;
		}

		@Override
		public boolean func_146116_c(Minecraft mc, int x, int y) {
			if (!super.func_146116_c(mc, x, y)) {
				return false;
			}
			mc.field_71474_y.func_74303_b(); // as OptiFine's own sub-screens: what was changed so far is saved
			mc.func_147108_a(new SettingsScreen(from));
			return true;
		}
	}

	private static final class Slider extends GuiButton {
		private final Option option;
		private boolean held;

		Slider(int id, int x, int y, Option option) {
			super(id, x, y, 150, 20, option.text());
			this.option = option;
		}

		private void moveTo(int x) {
			float place = Math.max(0F, Math.min(1F, (x - (field_146128_h + 4)) / (float)(field_146120_f - 8)));
			option.set(Math.round(place * (option.values.length - 1)));
			field_146126_j = option.text();
		}

		@Override
		public int func_146114_a(boolean over) {
			return 0; // the dark background, as on the game's sliders
		}

		@Override
		public boolean func_146116_c(Minecraft mc, int x, int y) {
			if (!super.func_146116_c(mc, x, y)) {
				return false;
			}
			held = true;
			moveTo(x);
			return true;
		}

		@Override
		public void func_146118_a(int x, int y) {
			held = false;
		}

		@Override
		public void func_146119_b(Minecraft mc, int x, int y) {
			if (!field_146125_m) {
				return;
			}
			if (held) {
				moveTo(x);
			}
			int knob = field_146128_h + option.now() * (field_146120_f - 8) / (option.values.length - 1);
			mc.func_110434_K().func_110577_a(field_146122_a);
			GlStateManager.func_179131_c(1F, 1F, 1F, 1F);
			func_73729_b(knob, field_146129_i, 0, 66, 4, 20);
			func_73729_b(knob + 4, field_146129_i, 196, 66, 4, 20);
		}
	}

	private static boolean plain; // the glass has failed in this run of the game

	private final GuiScreen from;
	private final SettingsPanel panel = new SettingsPanel(this::back, this::click);

	SettingsScreen(GuiScreen from) {
		this.from = from;
	}

	private void back() {
		field_146297_k.func_147108_a(from);
	}

	/** The sound of the game's buttons. */
	private void click() {
		new GuiButton(0, 0, 0, "").func_146113_a(field_146297_k.func_147118_V());
	}

	private void failed(Throwable t) {
		plain = true;
		MGL.LOG.warn("Graft: the settings are shown as plain buttons", t);
		free();
		func_73866_w_();
	}

	private void free() {
		panel.release();
		try {
			Glass.release();
		} catch (Throwable t) { // must not keep the screen from closing
			MGL.LOG.warn("Graft: textures of the settings screen not released: {}", t.toString());
		}
	}

	/** The mouse in pixels. The game rounds it to GUI units, 4 pixels or more apart; the exact place if it is the same one. */
	private float pixelX(int x) {
		int exact = Mice.getX();
		return Glass.width > 0 && exact * field_146294_l / Glass.width == x ? exact + 0.5F : (x + 0.5F) * Glass.width / Math.max(1, field_146294_l);
	}

	private float pixelY(int y) {
		int exact = Mice.getY();
		return Glass.height > 0 && field_146295_m - exact * field_146295_m / Glass.height - 1 == y ? Glass.height - exact - 0.5F
			: (y + 0.5F) * Glass.height / Math.max(1, field_146295_m);
	}

	@Override
	public void func_73866_w_() { // also after a change of the window's size; the panel lays itself out as it is drawn
		field_146292_n.clear();
		if (!plain) {
			return;
		}
		int left = field_146294_l / 2 - 155, top = field_146295_m / 6 - 12;
		for (Option option : Option.values()) {
			int i = option.ordinal(), x = left + i % 2 * 160, y = top + i / 2 * 21;
			field_146292_n.add(option.slider() ? new Slider(FIRST + i, x, y, option)
				: new GuiButton(FIRST + i, x, y, 150, 20, option.text()));
		}
		field_146292_n.add(new GuiButton(DONE, field_146294_l / 2 - 100, field_146295_m / 6 + 168 + 11, 200, 20, "Done"));
	}

	@Override
	public void func_146284_a(GuiButton button) {
		int i = button.field_146127_k - FIRST;
		if (button.field_146127_k == DONE) {
			back();
		} else if (i >= 0 && i < Option.values().length) {
			Option option = Option.values()[i];
			if (!option.slider()) {
				option.set((option.now() + 1) % option.values.length);
				button.field_146126_j = option.text();
			}
		}
	}

	/** Closed, or another screen on top. */
	@Override
	public void func_146281_b() {
		super.func_146281_b();
		free();
	}

	@Override
	public void func_73864_a(int x, int y, int button) throws IOException {
		super.func_73864_a(x, y, button);
		if (!plain && button == 0) {
			try {
				panel.click(pixelX(x), pixelY(y));
			} catch (Throwable t) {
				failed(t);
			}
		}
	}

	@Override
	public void func_146286_b(int x, int y, int button) {
		super.func_146286_b(x, y, button);
		if (button == 0) {
			panel.release();
		}
	}

	@Override
	public void func_146274_d() throws IOException {
		super.func_146274_d();
		int turn = Mice.getEventDWheel();
		if (turn != 0) {
			panel.wheel(turn);
		}
	}

	@Override
	public void func_73869_a(char c, int key) throws IOException {
		super.func_73869_a(c, key); // ESC
		panel.key(key);
	}

	@Override
	public void func_73863_a(int x, int y, float ticks) {
		if (!plain) {
			if (field_146297_k.field_71441_e == null) {
				func_146276_q_(); // no world: the game's dirt is what the glass lies on
			}
			try {
				if (panel.draw(pixelX(x), pixelY(y), field_146294_l)) {
					super.func_73863_a(x, y, ticks); // no buttons, but whatever Lunar adds to every screen
					return;
				}
				throw new IllegalStateException("no picture to draw on");
			} catch (Throwable t) {
				failed(t);
			}
		}
		func_146276_q_();
		func_73732_a(field_146289_q, "Graft Settings", field_146294_l / 2, 15, 0xFFFFFF);
		super.func_73863_a(x, y, ticks);
		for (GuiButton b : field_146292_n) {
			int i = b.field_146127_k - FIRST;
			if (i < 0 || i >= Option.values().length || !b.func_146115_a()) { // the mouse is not over it
				continue;
			}
			int line = field_146295_m / 6 + 108;
			for (String text : field_146289_q.func_78271_c(Option.values()[i].about, 310)) {
				func_73732_a(field_146289_q, text, field_146294_l / 2, line, 0xC0C0C0);
				line += 11;
			}
		}
	}
}
