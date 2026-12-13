package com.ephemera.ui;

import com.ephemera.visuals.TerrainFilterPreview;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Persistent description area for wide layouts. Text is wrapped only when its source changes. */
final class OptionHelp {
	private record Line(FormattedCharSequence text, int color, int gap) {}

	private final List<Line> lines = new ArrayList<>();
	private final HitchChart hitchChart = new HitchChart();
	private final MotionChart motionChart = new MotionChart();
	private final FrameIntervalPreview intervals = new FrameIntervalPreview();
	private final MotionStepPreview motion = new MotionStepPreview();
	private CameraRecoveryPreview recovery;
	private int baseLevel;
	private int enhancedLevel;
	private String baseLabel;
	private String enhancedLabel;
	private SettingRow row;
	private SettingsTab page;
	private boolean searching;
	private boolean modified;
	private boolean enabled;
	private String gate;
	private int textHeight;
	private int offset;
	private int maxOffset;
	private long statRefresh;

	SettingRow selection() {
		return row;
	}

	boolean scroll(double amount) {
		if (maxOffset == 0) return false;
		offset = Math.clamp(offset - Math.round(amount * 36), 0, maxOffset);
		return true;
	}

	void invalidate() {
		page = null;
		row = null;
		offset = maxOffset = 0;
	}

	void render(GuiGraphicsExtractor g, Font font, int x, int y, int w, int h, SettingsTab tab,
			boolean search, SettingRow selected, String gateTag, int mouseX, int mouseY, int displayHz,
			TerrainFilterPreview terrain) {
		SettingRow next = selected != null && selected.hasTooltip() ? selected : null;
		boolean active = next != null && next.enabled();
		boolean changed = next instanceof SettingRow.OptionRow<?> option && option.binding.modified();
		long refresh = next instanceof SettingRow.Stat stat ? stat.refreshedAtNs() : 0L;
		if (next != row || page != tab || search != searching || changed != modified
				|| active != enabled || !Objects.equals(gate, gateTag) || refresh != statRefresh) {
			if (next != row || page != tab) offset = 0;
			statRefresh = refresh;
			page = tab;
			searching = search;
			row = next;
			gate = gateTag;
			enabled = active;
			modified = changed;
			wrap(font, w - 18);
			maxOffset = Math.max(0, textHeight + 18 - h);
			offset = Math.min(offset, maxOffset);
		}

		UiTheme.box(g, x, y, w, h, UiTheme.PANEL_HEADER);
		int available = h - textHeight - 18;
		int banner = Math.min(46, available);
		var timeline = row instanceof SettingRow.Stat stat ? stat.timeline() : null;
		var steps = row instanceof SettingRow.Stat stat ? stat.motionTimeline() : null;
		Component inspect = null;
		if (terrain != null && available >= 56 && isTerrainSetting(row)) {
			banner = 56;
			drawTerrainComparison(g, font, x, y, w, terrain);
		} else if (steps != null && available >= MotionChart.HEIGHT) {
			inspect = INSPECT;
			banner = MotionChart.HEIGHT;
			motionChart.draw(g, font, x, y, w, steps, mouseX, mouseY);
		} else if (timeline != null && available >= HitchChart.HEIGHT) {
			inspect = INSPECT;
			banner = HitchChart.HEIGHT;
			hitchChart.draw(g, font, x, y, w, timeline, mouseX, mouseY);
		} else if (active && available >= CameraRecoveryPreview.HEIGHT && row instanceof SettingRow.Toggle toggle
				&& "visualSmoothThirdPersonCamera".equals(toggle.binding.id())) {
			banner = CameraRecoveryPreview.HEIGHT;
			inspect = PREVIEW_CAMERA;
			if (recovery == null) recovery = new CameraRecoveryPreview();
			recovery.draw(g, font, x, y, w, mouseX, mouseY, toggle.binding.get());
		} else if (active && displayHz >= 20 && displayHz <= 1000 && available >= MotionStepPreview.HEIGHT
				&& row instanceof SettingRow.Toggle toggle && ("windowsMouseResampling".equals(toggle.binding.id())
				|| "framePacerSubMsTimer".equals(toggle.binding.id()))) {
			banner = MotionStepPreview.HEIGHT;
			motion.draw(g, font, x, y, w, displayHz, toggle.binding.get(), "framePacerSubMsTimer".equals(toggle.binding.id()));
		} else if (displayHz > 0 && available >= FrameIntervalPreview.HEIGHT
				&& row instanceof SettingRow.Slider<?> slider && slider.binding instanceof FrameRateLimitBinding cap) {
			banner = FrameIntervalPreview.HEIGHT;
			intervals.draw(g, font, x, y, w, cap.get(), displayHz);
		} else if (available >= 44 && row instanceof SettingRow.Slider<?> slider
				&& slider.binding instanceof Binding.Vanilla<?> vanilla
				&& vanilla.option == Minecraft.getInstance().options.fov()) {
			banner = Math.min(78, available);
			viewAngle(g, x, y, w, banner, (Integer) slider.shown());
		} else if (banner >= 30) {
			horizon(g, x, y, w, banner);
		} else {
			banner = 0;
		}
		if (maxOffset > 0) {
			int thumb = Math.max(8, h * h / (h + maxOffset));
			int top = y + (h - thumb) * offset / maxOffset;
			UiTheme.box(g, x + w - 4, top, 2, thumb, UiTheme.ACCENT_TEXT);
		}
		int ty = y + banner + 9 - offset;
		g.enableScissor(x, y, x + w, y + h);
		for (Line line : lines) {
			ty += line.gap;
			g.text(font, line.text, x + 9, ty, line.color, false);
			ty += 12;
		}
		if (inspect != null && ty + 18 <= y + h) {
			g.text(font, UiTheme.fit(font, inspect.getString(), w - 18), x + 9, ty + 5, UiTheme.TEXT_DIM, false);
		}
		int shortcutHeight = 27 + KEYS.length * 13;
		if (ty + shortcutHeight + 2 <= y + h && row == null) {
			int sy = y + h - shortcutHeight;
			g.fill(x + 9, sy, x + w - 9, sy + 1, UiTheme.BORDER);
			g.text(font, SHORTCUTS, x + 9, sy + 8, UiTheme.ACCENT_TEXT, false);
			for (int i = 0; i < KEYS.length; i++) {
				int ky = sy + 23 + i * 13;
				g.text(font, KEYS[i], x + 9, ky, UiTheme.TEXT, false);
				g.text(font, UiTheme.fit(font, ACTIONS[i].getString(), w - 62), x + 53, ky, UiTheme.TEXT_DIM, false);
			}
		}
		g.disableScissor();
	}

	private static final Component COMPARE = Component.translatable("ephemera.ui.compareTerrain");
	private static final Component EPHEMERA = Component.translatable("ephemera.group.ephemera");
	private static final Component MINECRAFT = Component.translatable("ephemera.group.minecraft");

	private static boolean isTerrainSetting(SettingRow row) {
		if (row == null || row instanceof SettingRow.Stat) return true;
		if (!(row instanceof SettingRow.OptionRow<?> option)) return false;
		if (option.binding instanceof Binding.Vanilla<?> vanilla) {
			var options = Minecraft.getInstance().options;
			return vanilla.option == options.textureFiltering() || vanilla.option == options.maxAnisotropyBit()
				|| vanilla.option == options.mipmapLevels();
		}
		return "visualCrispMipmaps".equals(option.binding.id()) || "visualAnisotropicLevel".equals(option.binding.id());
	}

	private void drawTerrainComparison(GuiGraphicsExtractor g, Font font, int x, int y, int w, TerrainFilterPreview terrain) {
		if (enhancedLevel != terrain.enhancedLevel() || baseLevel != terrain.minecraftLevel()) {
			enhancedLevel = terrain.enhancedLevel();
			baseLevel = terrain.minecraftLevel();
			enhancedLabel = enhancedLevel + "×";
			baseLabel = baseLevel <= 1 ? Component.translatable("ephemera.filter.standard").getString() : baseLevel + "×";
		}
		UiTheme.box(g, x, y, w, 56, UiTheme.PANEL);
		g.text(font, UiTheme.fit(font, COMPARE.getString(), w - 16), x + 8, y + 6, UiTheme.ACCENT_TEXT, false);
		filterKey(g, font, x + 8, y + 19, w - 16, "F1", EPHEMERA, enhancedLabel, UiTheme.ACCENT);
		filterKey(g, font, x + 8, y + 36, w - 16, "F1+C", MINECRAFT, baseLabel, UiTheme.TRACK);
	}

	private static void filterKey(GuiGraphicsExtractor g, Font font, int x, int y, int w,
			String key, Component name, String level, int color) {
		UiTheme.box(g, x, y, 30, 14, color);
		int baseline = UiTheme.centerY(font, y, 14);
		g.text(font, key, x + (30 - font.width(key)) / 2, baseline, UiTheme.TEXT, false);
		int right = x + w - font.width(level);
		g.text(font, UiTheme.fit(font, name.getString(), right - x - 39), x + 35, baseline, UiTheme.TEXT, false);
		g.text(font, level, right, baseline, UiTheme.TEXT_DIM, false);
	}

	private static final Component INSPECT = Component.translatable("ephemera.chart.inspect");
	private static final Component PREVIEW_CAMERA = Component.translatable("ephemera.camera.inspect");
	private static final Component SHORTCUTS = Component.translatable("ephemera.ui.shortcuts");
	private static final String[] KEYS = {"Ctrl+F", "Ctrl+M", "Ctrl+Z", "Del"};
	private static final Component[] ACTIONS = {Component.translatable("ephemera.ui.findOption"),
		Component.translatable("ephemera.ui.changedOnly"),
		Component.translatable("ephemera.ui.undoChange"), Component.translatable("ephemera.ui.resetOption")};

	private void wrap(Font font, int width) {
		lines.clear();
		textHeight = 0;
		if (row == null) {
			add(font, width, Component.translatable(searching ? "ephemera.ui.resultsTitle" : page.titleKey()), UiTheme.ACCENT_TEXT, 0);
			add(font, width, Component.translatable(searching ? "ephemera.ui.resultsHelp" : page.subtitleKey()), UiTheme.TEXT, 6);
			return;
		}
		add(font, width, row.title(), UiTheme.ACCENT_TEXT, 0);
		if (gate != null) add(font, width, Component.literal(gate), UiTheme.WARN, 4);
		if (row instanceof SettingRow.OptionRow<?> option) {
			String note = option.requiresNote();
			if (note != null) add(font, width, Component.literal(note), UiTheme.WARN, 4);
		}
		add(font, width, row.description(), UiTheme.TEXT, 6);
		add(font, width, row.defaultText(), UiTheme.TEXT_DIM, 6);
		if (modified && enabled) add(font, width, Component.translatable("ephemera.ui.resetHint"), UiTheme.TEXT_DIM, 4);
	}

	private void add(Font font, int width, Component text, int color, int gap) {
		if (text == null) return;
		for (FormattedCharSequence line : font.split(text, width)) {
			lines.add(new Line(line, color, gap));
			textHeight += 12 + gap;
			gap = 0;
		}
	}

	// A small, stepped landscape drawn on the GUI pixel grid. No texture pack dependencies.
	private static final int[] RIDGE = {10, 12, 14, 17, 14, 12, 9, 8, 9, 11, 13, 11, 8, 7, 8, 10, 12, 11, 9, 8};
	private static final int[] SHORE = {9, 7, 6, 6, 4, 4, 3, 3, 2, 2, 2, 3, 3, 5, 6, 6, 8, 7, 8, 9};

	// Project a fixed scene at the slider's vertical field of view, including uncommitted drags.
	// The preview is GUI geometry only and does not render the world a second time.
	private static void viewAngle(GuiGraphicsExtractor g, int x, int y, int w, int h, int degrees) {
		int cx = x + w / 2;
		int cy = y + h / 2;
		float scale = (float) (h / (100.0 * Math.tan(Math.toRadians(degrees * 0.5))));
		g.enableScissor(x, y, x + w, y + h);
		g.pose().pushMatrix();
		try {
			g.fillGradient(x, y, x + w, cy, 0xFF183357, 0xFF89DADD);
			g.fillGradient(x, cy, x + w, y + h, 0xFF2C7384, 0xFF18344E);
			// Scale once so the lighthouse and shoreline keep their proportions while dragging.
			g.pose().translate(cx, cy);
			g.pose().scale(scale, scale);
			g.fill(33, -26, 42, -17, 0xFFFFE9B5);
			for (int i = 0; i < RIDGE.length; i++) {
				int left = (i - RIDGE.length / 2) * 10;
				int peak = 6 - RIDGE[i];
				g.fill(left, peak, left + 10, 0, 0xFF295170);
				if (RIDGE[i] >= 14) g.fill(left, peak, left + 10, peak + 2, 0xFFA2D1DD);
			}
			g.fill(-56, 6, 56, 9, 0xFF153A41);
			g.fill(-56, 9, 56, 10, 0xFF9CCFBD);
			for (int i = -3; i <= 3; i++) {
				if (i == 0) continue;
				int size = i % 2 == 0 ? 4 : 3;
				for (int tier = 1; tier <= 3; tier++) {
					int radius = size * tier / 2;
					int top = 9 - (6 - tier) * size;
					g.fill(i * 16 - radius, top, i * 16 + radius, top + size * 2, 0xFF123343);
				}
			}
			g.fill(-6, -12, 6, 9, 0xFFFFE8BE);
			g.fill(0, -12, 6, 9, 0xFFB79482);
			g.fill(-6, -4, 6, 1, 0xFFD55646);
			g.fill(-4, -18, 4, -12, 0xFFFFC554);
			g.fill(-8, -20, 8, -18, 0xFF963A36);
			g.fill(-5, -23, 5, -20, 0xFFE5634B);
		} finally {
			g.pose().popMatrix();
			g.disableScissor();
		}
	}

	static void horizon(GuiGraphicsExtractor g, int x, int y, int w, int h) {
		int bottom = y + h;
		g.fillGradient(x, y, x + w, bottom, 0xFF183357, 0xFF89DADD);
		UiTheme.box(g, x + w * 7 / 10, y + h / 4, 9, 9, 0xFFFFE9B5);
		for (int i = 0; i < RIDGE.length; i++) {
			int left = x + i * w / RIDGE.length;
			int right = x + (i + 1) * w / RIDGE.length;
			int peak = bottom - RIDGE[i] * h / 25;
			g.fill(left, peak, right, bottom, 0xFF295170);
			if (RIDGE[i] >= 14) g.fill(left, peak, right, peak + 2, 0xFFA2D1DD);
			g.fill(left, bottom - SHORE[i] * h / 25, right, bottom, 0xFF142C40);
		}
	}
}
