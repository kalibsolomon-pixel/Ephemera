package com.ephemera.ui;

import com.ephemera.api.EphemeraApi;
import com.ephemera.api.EphemeraVisibilityProvider;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.FrameBudget;
import com.ephemera.core.diagnostics.FrameMetrics;
import com.ephemera.visuals.VisualsDiagnostics;
import com.ephemera.visuals.VisualsRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

import java.util.Locale;

/** Compact corner frame-time and culling readout, enabled by {@code diagnosticsHudOverlay}. */
public final class DiagnosticsHud {
	private static final int MARGIN = 6;
	private static final int PAD = 3;
	/** 2 px accent spine inside the card's 1 px border, left of every line of text. */
	private static final int ACCENT_W = 2;
	private static final int LOGO_SIZE = 9;
	private static final int LOGO_GAP = 3;
	// Re-format the HUD text at 10 Hz instead of every frame: users enable this overlay to measure
	// lows, and per-frame String.format + Optional chains would inject the jitter they measure.
	private static final long TEXT_REFRESH_INTERVAL_NS = 100_000_000L;
	// Sparkline: the 120 most recent frame times in a 16px strip, banded at the 120/60 FPS marks.
	private static final int GRAPH_BARS = 120;
	private static final int GRAPH_H = 16;
	private static final int GRAPH_GAP = 2;
	private static final float GOOD_MS = 8.33f;
	private static final float WARN_MS = 16.67f;
	// The box width moves in 8 px buckets so right-anchored corners hold still while digit counts
	// fluctuate; shrinking also waits for a full two-bucket drop (lazy-shrink hysteresis).
	private static final int BOX_W_SNAP = 8;
	private static final int BOX_W_SHRINK = 2 * BOX_W_SNAP;
	// Per-sparkline-column scratch; far wider than any plausible HUD text, clamped on use.
	private static final int MAX_SPARK_COLS = 512;

	private static final int LINES = 4;
	private static final int[] MAX_SEGS = {1, 3, 2, 1};
	private static final String[][] SEGS = new String[LINES][];
	private static final int[][] SEG_COLORS = new int[LINES][];
	private static final int[] SEG_COUNT = new int[LINES];
	private static final float[] FRAME_MS = new float[GRAPH_BARS];
	private static final int[] COL_H = new int[MAX_SPARK_COLS];
	private static final int[] COL_COLOR = new int[MAX_SPARK_COLS];

	private static String version = "";
	private static long cachedTextAtNs;
	private static int boxWidth;
	private static int cachedTargetFps;
	private static float cachedBudgetMs;

	static {
		for (int i = 0; i < LINES; i++) {
			SEGS[i] = new String[MAX_SEGS[i]];
			SEG_COLORS[i] = new int[MAX_SEGS[i]];
		}
	}

	private DiagnosticsHud() {}

	public static void render(GuiGraphicsExtractor g) {
		EphemeraConfig cfg = VisualsRuntime.cfg();
		if (!cfg.diagnosticsHudOverlay) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		// Stand down for F1's hidden HUD and for the vanilla debug screen: two overlays fighting
		// over the top-left corner helps nobody.
		if (mc.gui.hud.isHidden() || mc.getDebugOverlay().showDebugScreen()) {
			return;
		}
		long now = System.nanoTime();
		// The zero count covers startup before the interval has elapsed at least once.
		if (SEG_COUNT[0] == 0 || now - cachedTextAtNs >= TEXT_REFRESH_INTERVAL_NS) {
			refreshLines(mc);
			// Stamp only after a successful refresh so a throwing refresh is retried next frame.
			cachedTextAtNs = now;
		}

		Font font = mc.font;
		int lineH = font.lineHeight + 1;
		int width = 0;
		int textH = 0;
		for (int i = 0; i < LINES; i++) {
			int segs = SEG_COUNT[i];
			if (segs == 0) {
				continue;
			}
			int lineW = 0;
			for (int j = 0; j < segs; j++) {
				lineW += font.width(SEGS[i][j]);
			}
			if (i == 0) {
				lineW += LOGO_SIZE + LOGO_GAP;
			}
			width = Math.max(width, lineW);
			textH += lineH;
		}
		boolean graph = cfg.diagnosticsHudGraph;
		boxWidth = snappedBoxWidth(width, boxWidth);
		int boxW = boxWidth;
		int boxH = textH + PAD * 2 - 1 + (graph ? GRAPH_GAP + GRAPH_H : 0);

		EphemeraConfig.DiagnosticsHudCorner corner = cfg.diagnosticsHudCorner;
		boolean left = corner == EphemeraConfig.DiagnosticsHudCorner.TOP_LEFT
			|| corner == EphemeraConfig.DiagnosticsHudCorner.BOTTOM_LEFT;
		boolean top = corner == EphemeraConfig.DiagnosticsHudCorner.TOP_LEFT
			|| corner == EphemeraConfig.DiagnosticsHudCorner.TOP_RIGHT;
		int x = left ? MARGIN : Math.max(0, g.guiWidth() - MARGIN - boxW);
		int y = top ? MARGIN : Math.max(0, g.guiHeight() - MARGIN - boxH);

		UiTheme.box(g, x, y, boxW, boxH, UiTheme.HUD_BACK);
		UiTheme.outline(g, x, y, boxW, boxH, UiTheme.BORDER);
		// The accent spine sits inside the border and every line of text clears it.
		g.fill(x + 1, y + 1, x + 1 + ACCENT_W, y + boxH - 1, UiTheme.ACCENT_LINE);
		int padX = PAD + ACCENT_W;
		int ty = y + PAD;
		int dividerY = 0;
		for (int i = 0; i < LINES; i++) {
			int segs = SEG_COUNT[i];
			if (segs == 0) {
				continue;
			}
			int textX = x + padX;
			if (i == 0) {
				UiTheme.drawLogo(g, textX, ty, LOGO_SIZE);
				textX += LOGO_SIZE + LOGO_GAP;
				// Hairline under the identity title row, separating it from the live metrics.
				if (SEG_COUNT[1] > 0) {
					dividerY = ty + lineH - 1;
				}
			}
			for (int j = 0; j < segs; j++) {
				String seg = SEGS[i][j];
				g.text(font, seg, textX, ty, SEG_COLORS[i][j], true);
				textX += font.width(seg);
			}
			ty += lineH;
		}
		if (dividerY > 0) {
			g.fill(x + 1 + ACCENT_W, dividerY, x + boxW - 1, dividerY + 1, UiTheme.DIVIDER);
		}
		if (graph) {
			drawSparkline(g, x + padX, ty + GRAPH_GAP, boxW - padX - PAD);
		}
	}

	private static void refreshLines(Minecraft mc) {
		EphemeraConfig cfg = VisualsRuntime.cfg();
		FrameMetrics.Snapshot s = VisualsDiagnostics.snapshot();
		cachedTargetFps = VisualsDiagnostics.targetFps(mc);
		cachedBudgetMs = cachedTargetFps > 0 ? 1000.0f / cachedTargetFps : 0.0f;
		if (version.isEmpty()) {
			// Resolved once; retrying until the API registers is free because an unresolved
			// version stays empty and re-checks on the next 10 Hz refresh.
			version = EphemeraApi.get().map(EphemeraApi.Service::version).orElse("");
		}
		String backend = VisualsDiagnostics.backendName();
		// The version is empty until the API registers, so collapse the gap instead of printing one.
		setSeg(0, version.isEmpty() ? "Ephemera  " + backend : "Ephemera " + version + "  " + backend, UiTheme.TEXT);
		if (s.samples() == 0) {
			setSeg(1, hudText("ephemera.hud.fps", mc.getFps()), UiTheme.TEXT);
			setSeg(2, "...", UiTheme.TEXT);
		} else {
			// FPS stays bright white; only the low-percentile and p99 tokens carry target-aware health colors.
			set(1, 0, hudText("ephemera.hud.fps", String.format(Locale.ROOT, "%.0f", s.avgFps())), UiTheme.TEXT);
			set(1, 1, hudText("ephemera.hud.onePercentLow", String.format(Locale.ROOT, "%.0f", s.onePercentLowFps())),
				UiTheme.lowFpsColor(s.onePercentLowFps(), cachedTargetFps, UiTheme.TEXT));
			set(1, 2, hudText("ephemera.hud.pointOnePercentLow", String.format(Locale.ROOT, "%.0f", s.pointOnePercentLowFps())),
				UiTheme.lowFpsColor(s.pointOnePercentLowFps(), cachedTargetFps, UiTheme.TEXT));
			SEG_COUNT[1] = 3;
			set(2, 0, hudText("ephemera.hud.medianMs", String.format(Locale.ROOT, "%.2f", s.medianMs())), UiTheme.TEXT);
			set(2, 1, hudText("ephemera.hud.p99Ms", String.format(Locale.ROOT, "%.2f", s.p99Ms())),
				UiTheme.frameTimeColor((float) s.p99Ms(), cachedBudgetMs));
			SEG_COUNT[2] = 2;
		}
		int visSections = VisualsDiagnostics.cullingStat(
			"LevelExtractorCullingMixin", cfg.diagnosticsHudOverlay, EphemeraVisibilityProvider::visibleSectionCount);
		int occEntities = VisualsDiagnostics.cullingStat(
			"EntityOcclusionMixin", cfg.entityOcclusionCulling, EphemeraVisibilityProvider::occludedEntityCount);
		int occBlockEntities = VisualsDiagnostics.cullingStat(
			"BlockEntityOcclusionMixin", cfg.blockEntityOcclusionCulling, EphemeraVisibilityProvider::occludedBlockEntityCount);
		if (visSections >= 0 || occEntities >= 0 || occBlockEntities >= 0) {
			setSeg(3, hudText("ephemera.hud.culling",
				formatStat(visSections), formatStat(occEntities), formatStat(occBlockEntities)), UiTheme.TEXT_DIM);
		} else {
			SEG_COUNT[3] = 0;
		}
	}

	private static String hudText(String key, Object... args) {
		return Component.translatable(key, args).getString();
	}

	static String formatStat(int value) {
		return value < 0 ? "–" : Integer.toString(value);
	}

	/** Live unfilled frametime point-line trace in a sunken trough, over target or 120/60 FPS hairlines. */
	private static void drawSparkline(GuiGraphicsExtractor g, int gx, int gy, int gw) {
		int n = VisualsDiagnostics.copyRecentFrameMs(FRAME_MS, GRAPH_BARS);
		// The 1 px trough border leaves a 2 px-wider interior; nothing to plot inside a thinner strip.
		int columns = Math.min(gw - 2, COL_H.length);
		if (n <= 0 || columns <= 0) {
			return;
		}
		float budgetMs = cachedBudgetMs;
		float peak = budgetMs > 0f ? Math.max(WARN_MS, budgetMs * FrameBudget.WARN_MULTIPLIER) : WARN_MS;
		for (int i = 0; i < n; i++) {
			if (FRAME_MS[i] > peak) {
				peak = FRAME_MS[i];
			}
		}
		int innerH = GRAPH_H - 2;
		float scale = innerH / peak;
		UiTheme.box(g, gx, gy, gw, GRAPH_H, UiTheme.SURFACE_SUNKEN);
		UiTheme.outline(g, gx, gy, gw, GRAPH_H, UiTheme.BORDER);
		int bottom = gy + GRAPH_H - 1;
		if (budgetMs > 0f) {
			int yTarget = Math.max(gy + 1, Math.min(bottom - 1, bottom - Math.round(budgetMs * scale)));
			g.fill(gx + 1, yTarget, gx + 1 + columns, yTarget + 1, UiTheme.GRID);
		} else {
			int y120 = Math.max(gy + 1, Math.min(bottom - 1, bottom - Math.round(GOOD_MS * scale)));
			int y60 = Math.max(gy + 1, Math.min(bottom - 1, bottom - Math.round(WARN_MS * scale)));
			g.fill(gx + 1, y120, gx + 1 + columns, y120 + 1, UiTheme.GRID);
			g.fill(gx + 1, y60, gx + 1 + columns, y60 + 1, UiTheme.TEXT_FAINT);
		}
		int painted = aggregateSparkColumns(FRAME_MS, n, GRAPH_BARS, columns, innerH, scale, budgetMs, COL_H, COL_COLOR);
		int prevY = -1;
		int prevColor = 0;
		for (int x = 0; x < painted; x++) {
			if (COL_H[x] <= 0) {
				prevY = -1;
				continue;
			}
			int y = bottom - COL_H[x];
			int color = COL_COLOR[x];
			if (prevY >= 0 && y != prevY) {
				int topY = Math.min(y, prevY);
				int botY = Math.max(y, prevY);
				int edgeColor = UiTheme.withAlpha(y < prevY ? color : prevColor, 0.72);
				g.fill(gx + 1 + x, topY, gx + 2 + x, botY + 1, edgeColor);
			}
			g.fill(gx + 1 + x, y, gx + 2 + x, y + 1, color);
			prevY = y;
			prevColor = color;
		}
	}

	/**
	 * Peak-preserving per-column aggregation for the sparkline using target-aware budget coloring
	 * ({@code budgetMs <= 0} uses legacy 120/60 FPS bands). Writes bar heights (in {@code 1..innerH})
	 * and colors into the caller's scratch arrays; entries for columns without a sample stay at 0.
	 */
	static int aggregateSparkColumns(float[] frameMs, int n, int bars, int columns, int innerH, float scale,
		float budgetMs, int[] colH, int[] colColor) {
		java.util.Arrays.fill(colH, 0, columns, 0);
		java.util.Arrays.fill(colColor, 0, columns, 0);
		int painted = 0;
		for (int i = 0; i < n; i++) {
			int x0 = i * columns / bars;
			// A sample whose pixel slice rounds to zero still paints its own column, so a stutter
			// spike can never be silently dropped when the strip is narrower than the sample count.
			int x1 = Math.min(columns, Math.max(x0 + 1, (i + 1) * columns / bars));
			float ms = frameMs[i];
			int h = Math.max(1, Math.min(innerH, Math.round(ms * scale)));
			int color = UiTheme.frameTimeColor(ms, budgetMs);
			for (int x = x0; x < x1; x++) {
				if (h >= colH[x]) {
					colH[x] = h;
					colColor[x] = color;
				}
			}
			if (x1 > painted) {
				painted = x1;
			}
		}
		return painted;
	}

	/** Legacy explicit-threshold sparkline overload retained for tests. */
	static int aggregateSparkColumns(float[] frameMs, int n, int bars, int columns, int innerH, float scale,
		float goodMs, float warnMs, int[] colH, int[] colColor) {
		java.util.Arrays.fill(colH, 0, columns, 0);
		java.util.Arrays.fill(colColor, 0, columns, 0);
		int painted = 0;
		for (int i = 0; i < n; i++) {
			int x0 = i * columns / bars;
			int x1 = Math.min(columns, Math.max(x0 + 1, (i + 1) * columns / bars));
			float ms = frameMs[i];
			int h = Math.max(1, Math.min(innerH, Math.round(ms * scale)));
			int color = ms < goodMs ? UiTheme.GOOD : ms < warnMs ? UiTheme.WARN : UiTheme.BAD;
			for (int x = x0; x < x1; x++) {
				if (h >= colH[x]) {
					colH[x] = h;
					colColor[x] = color;
				}
			}
			if (x1 > painted) {
				painted = x1;
			}
		}
		return painted;
	}

	/**
	 * Box width quantized to 8 px buckets, covering the text, both paddings, and the accent spine:
	 * growth applies at once (text is never clipped), while shrinking waits for a two-bucket drop,
	 * so right-anchored corners stop jittering when FPS or millisecond digit counts fluctuate.
	 */
	static int snappedBoxWidth(int measuredTextWidth, int current) {
		int needed = measuredTextWidth + PAD * 2 + ACCENT_W;
		int snapped = Math.max(BOX_W_SNAP, (needed + BOX_W_SNAP - 1) / BOX_W_SNAP * BOX_W_SNAP);
		if (snapped >= current) {
			return snapped;
		}
		return snapped <= current - BOX_W_SHRINK ? snapped : current;
	}

	private static void setSeg(int line, String text, int color) {
		SEGS[line][0] = text;
		SEG_COLORS[line][0] = color;
		SEG_COUNT[line] = text.isEmpty() ? 0 : 1;
	}

	private static void set(int line, int idx, String text, int color) {
		SEGS[line][idx] = text;
		SEG_COLORS[line][idx] = color;
	}
}
