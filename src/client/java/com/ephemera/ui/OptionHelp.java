package com.ephemera.ui;

import static com.ephemera.ui.VideoPalette.colors;

import com.ephemera.visuals.TerrainFilterPreview;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;

/** Optional live diagrams inside delayed row tooltips. Ordinary settings only show text. */
final class OptionHelp {
	enum Preview {
		NONE(0), TERRAIN(56), MOTION(MotionChart.HEIGHT), HITCHES(HitchChart.HEIGHT),
		RECOVERY(CameraRecoveryPreview.HEIGHT), STEPS(MotionStepPreview.HEIGHT),
		INTERVALS(FrameIntervalPreview.HEIGHT), FOV(72);

		final int height;

		Preview(int height) {
			this.height = height;
		}
	}

	private HitchChart hitchChart;
	private MotionChart motionChart;
	private FrameIntervalPreview intervals;
	private MotionStepPreview motion;
	private CameraRecoveryPreview recovery;
	private int baseLevel;
	private int enhancedLevel;
	private String baseLabel;
	private String enhancedLabel;
	private Language cachedLang;
	private String compareText;
	private String ephemeraText;
	private String minecraftText;

	Preview preview(SettingRow row, int displayHz, TerrainFilterPreview terrain) {
		if (row instanceof SettingRow.Stat stat) {
			if (stat.motionTimeline() != null) return Preview.MOTION;
			if (stat.timeline() != null) return Preview.HITCHES;
		}
		if (terrain != null && isTerrainSetting(row)) return Preview.TERRAIN;
		if (row instanceof SettingRow.Toggle toggle && toggle.enabled()) {
			String id = toggle.binding.id();
			if ("visualSmoothThirdPersonCamera".equals(id)) return Preview.RECOVERY;
			if (displayHz >= 20 && displayHz <= 1000
					&& ("windowsMouseResampling".equals(id) || "framePacerSubMsTimer".equals(id))) return Preview.STEPS;
		}
		if (row instanceof SettingRow.Slider<?> slider) {
			if (displayHz > 0 && slider.binding instanceof FrameRateLimitBinding) return Preview.INTERVALS;
			if (slider.binding instanceof Binding.Vanilla<?> vanilla
					&& vanilla.option == Minecraft.getInstance().options.fov()) return Preview.FOV;
		}
		return Preview.NONE;
	}

	void draw(Preview preview, GuiGraphicsExtractor g, Font font, int x, int y, int w, SettingRow row,
			int mouseX, int displayHz, TerrainFilterPreview terrain) {
		// Scrub a timeline horizontally from its source row, without stealing clicks below it.
		int middle = y + preview.height / 2;
		switch (preview) {
			case TERRAIN -> drawTerrainComparison(g, font, x, y, w, terrain);
			case MOTION -> {
				if (motionChart == null) motionChart = new MotionChart();
				motionChart.draw(g, font, x, y, w, ((SettingRow.Stat) row).motionTimeline(), mouseX, middle);
			}
			case HITCHES -> {
				if (hitchChart == null) hitchChart = new HitchChart();
				hitchChart.draw(g, font, x, y, w, ((SettingRow.Stat) row).timeline(), mouseX, middle);
			}
			case RECOVERY -> {
				if (recovery == null) recovery = new CameraRecoveryPreview();
				recovery.draw(g, font, x, y, w, mouseX, middle, ((SettingRow.Toggle) row).binding.get());
			}
			case STEPS -> {
				if (motion == null) motion = new MotionStepPreview();
				var toggle = (SettingRow.Toggle) row;
				motion.draw(g, font, x, y, w, displayHz, toggle.binding.get(), "framePacerSubMsTimer".equals(toggle.binding.id()));
			}
			case INTERVALS -> {
				if (intervals == null) intervals = new FrameIntervalPreview();
				intervals.draw(g, font, x, y, w, (Integer) ((SettingRow.Slider<?>) row).shown(), displayHz);
			}
			case FOV -> viewAngle(g, x, y, w, preview.height, (Integer) ((SettingRow.Slider<?>) row).shown());
			case NONE -> {}
		}
	}

	private static final Component COMPARE = Component.translatable("ephemera.ui.compareTerrain");
	private static final Component EPHEMERA = Component.translatable("ephemera.group.ephemera");
	private static final Component MINECRAFT = Component.translatable("ephemera.group.minecraft");

	private static boolean isTerrainSetting(SettingRow row) {
		if (!(row instanceof SettingRow.OptionRow<?> option)) return false;
		if (option.binding instanceof Binding.Vanilla<?> vanilla) {
			var options = Minecraft.getInstance().options;
			return vanilla.option == options.textureFiltering() || vanilla.option == options.maxAnisotropyBit()
				|| vanilla.option == options.mipmapLevels();
		}
		return "visualCrispMipmaps".equals(option.binding.id()) || "visualAnisotropicLevel".equals(option.binding.id());
	}

	private void drawTerrainComparison(GuiGraphicsExtractor g, Font font, int x, int y, int w, TerrainFilterPreview terrain) {
		Language lang = Language.getInstance();
		if (cachedLang != lang) {
			cachedLang = lang;
			compareText = COMPARE.getString();
			ephemeraText = EPHEMERA.getString();
			minecraftText = MINECRAFT.getString();
			baseLevel = -1;
		}
		if (enhancedLevel != terrain.enhancedLevel() || baseLevel != terrain.minecraftLevel()) {
			enhancedLevel = terrain.enhancedLevel();
			baseLevel = terrain.minecraftLevel();
			enhancedLabel = enhancedLevel + "×";
			baseLabel = baseLevel <= 1 ? Component.translatable("ephemera.filter.standard").getString() : baseLevel + "×";
		}
		UiTheme.box(g, x, y, w, 56, colors.raised);
		g.text(font, UiTheme.fit(font, compareText, w - 16), x + 8, y + 6, colors.ink, false);
		filterKey(g, font, x + 8, y + 19, w - 16, "F1", ephemeraText, enhancedLabel, colors.action);
		filterKey(g, font, x + 8, y + 36, w - 16, "F1+C", minecraftText, baseLabel, colors.track);
	}

	private static void filterKey(GuiGraphicsExtractor g, Font font, int x, int y, int w,
			String key, String name, String level, int color) {
		VideoSurface.draw(g, x, y, 30, 14, 4, color, 0);
		int baseline = UiTheme.centerY(font, y, 14);
		g.text(font, key, x + (30 - font.width(key)) / 2, baseline, color == colors.action ? colors.onAction : colors.panel, false);
		int right = x + w - font.width(level);
		g.text(font, UiTheme.fit(font, name, right - x - 39), x + 35, baseline, colors.text, false);
		g.text(font, level, right, baseline, colors.secondary, false);
	}

	// A small, stepped landscape drawn on the GUI pixel grid. No texture pack dependencies.
	private static final int[] RIDGE = {10, 12, 14, 17, 14, 12, 9, 8, 9, 11, 13, 11, 8, 7, 8, 10, 12, 11, 9, 8};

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
}
