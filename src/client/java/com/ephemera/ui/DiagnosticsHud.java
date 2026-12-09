package com.ephemera.ui;

import com.ephemera.api.EphemeraApi;
import com.ephemera.api.EphemeraVisibilityProvider;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.FrameMetrics;
import com.ephemera.visuals.VisualsDiagnostics;
import com.ephemera.visuals.VisualsRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

import java.util.Locale;

/** Compact corner frame-time and culling readout, enabled by {@code diagnosticsHudOverlay}. */
public final class DiagnosticsHud {
	private static final int MARGIN = 6;
	private static final int PAD = 3;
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

	private static final int LINES = 4;
	private static final int[] MAX_SEGS = {1, 3, 2, 1};
	private static final String[][] SEGS = new String[LINES][];
	private static final int[][] SEG_COLORS = new int[LINES][];
	private static final int[] SEG_COUNT = new int[LINES];
	private static final float[] FRAME_MS = new float[GRAPH_BARS];

	private static String version = "";
	private static long cachedTextAtNs;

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
		int boxW = width + PAD * 2;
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
		int ty = y + PAD;
		for (int i = 0; i < LINES; i++) {
			int segs = SEG_COUNT[i];
			if (segs == 0) {
				continue;
			}
			int textX = x + PAD;
			if (i == 0) {
				UiTheme.drawLogo(g, textX, ty, LOGO_SIZE);
				textX += LOGO_SIZE + LOGO_GAP;
			}
			for (int j = 0; j < segs; j++) {
				String seg = SEGS[i][j];
				g.text(font, seg, textX, ty, SEG_COLORS[i][j], true);
				textX += font.width(seg);
			}
			ty += lineH;
		}
		if (graph) {
			drawSparkline(g, x + PAD, ty + GRAPH_GAP, boxW - PAD * 2);
		}
	}

	private static void refreshLines(Minecraft mc) {
		FrameMetrics.Snapshot s = VisualsDiagnostics.snapshot();
		if (version.isEmpty()) {
			// Resolved once; retrying until the API registers is free because an unresolved
			// version stays empty and re-checks on the next 10 Hz refresh.
			version = EphemeraApi.get().map(EphemeraApi.Service::version).orElse("");
		}
		setSeg(0, "Ephemera " + version + "  " + VisualsDiagnostics.backendName(), UiTheme.TEXT);
		if (s.samples() == 0) {
			setSeg(1, "FPS " + mc.getFps(), UiTheme.TEXT);
			setSeg(2, "...", UiTheme.TEXT);
		} else {
			// FPS stays bright white; only the low-percentile and p99 tokens carry health colors.
			set(1, 0, String.format(Locale.ROOT, "FPS %.0f", s.avgFps()), UiTheme.TEXT);
			set(1, 1, String.format(Locale.ROOT, "  1%% low %.0f", s.onePercentLowFps()), lowColor(s.onePercentLowFps()));
			set(1, 2, String.format(Locale.ROOT, "  0.1%% %.0f", s.pointOnePercentLowFps()), lowColor(s.pointOnePercentLowFps()));
			SEG_COUNT[1] = 3;
			set(2, 0, String.format(Locale.ROOT, "%.2f ms med", s.medianMs()), UiTheme.TEXT);
			set(2, 1, String.format(Locale.ROOT, "  %.2f ms p99", s.p99Ms()), msColor(s.p99Ms()));
			SEG_COUNT[2] = 2;
		}
		// Ephemera installs its real visibility service at init; its built-in no-op provider
		// (an enum) reports constant zeros, so a zero row would read as bogus culling stats.
		EphemeraVisibilityProvider vis = VisualsDiagnostics.visibility();
		if (vis != null && !(vis instanceof Enum)) {
			setSeg(3, String.format(Locale.ROOT, "Sections %d  Occluded E %d  BE %d",
				vis.visibleSectionCount(), vis.occludedEntityCount(), vis.occludedBlockEntityCount()), UiTheme.TEXT_DIM);
		} else {
			SEG_COUNT[3] = 0;
		}
	}

	/** Live color-coded frametime bars over a faint 60 FPS reference hairline. */
	private static void drawSparkline(GuiGraphicsExtractor g, int gx, int gy, int gw) {
		int n = VisualsDiagnostics.copyRecentFrameMs(FRAME_MS, GRAPH_BARS);
		if (n <= 0 || gw <= 0) {
			return;
		}
		float peak = WARN_MS;
		for (int i = 0; i < n; i++) {
			if (FRAME_MS[i] > peak) {
				peak = FRAME_MS[i];
			}
		}
		float scale = (GRAPH_H - 1) / peak;
		int bottom = gy + GRAPH_H - 1;
		int refY = bottom - Math.round(WARN_MS * scale);
		g.fill(gx, refY, gx + gw, refY + 1, UiTheme.TEXT_FAINT);
		for (int i = 0; i < n; i++) {
			int x0 = gx + (i * gw) / GRAPH_BARS;
			int x1 = gx + ((i + 1) * gw) / GRAPH_BARS;
			if (x1 <= x0) {
				continue;
			}
			float ms = FRAME_MS[i];
			int barH = Math.max(1, Math.min(GRAPH_H - 1, Math.round(ms * scale)));
			int color = ms < GOOD_MS ? UiTheme.GOOD : ms < WARN_MS ? UiTheme.WARN : UiTheme.BAD;
			g.fill(x0, bottom - barH + 1, x1, bottom + 1, color);
		}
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

	private static int lowColor(double onePercentLow) {
		if (onePercentLow <= 0.0) {
			return UiTheme.TEXT;
		}
		return onePercentLow >= 60.0 ? UiTheme.GOOD : onePercentLow >= 30.0 ? UiTheme.WARN : UiTheme.BAD;
	}

	/** Frame-time health band shared with the sparkline: under 120 FPS good, under 60 FPS amber. */
	private static int msColor(double ms) {
		return ms < GOOD_MS ? UiTheme.GOOD : ms < WARN_MS ? UiTheme.WARN : UiTheme.BAD;
	}
}
