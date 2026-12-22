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
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.world.effect.MobEffectInstance;

import java.util.Optional;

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
	// Sparkline: the 120 most recent frame times in a 16px strip, banded at the target or 120/60 FPS marks.
	private static final int GRAPH_BARS = 120;
	private static final int GRAPH_H = 16;
	private static final int GRAPH_GAP = 2;
	private static final float GOOD_MS = 8.33f;
	private static final float WARN_MS = 16.67f;
	private static final float MAX_GRAPH_CEIL_MS = 150.0f;
	private static final int PEAK_LABEL_MIN_W = 72;
	private static final int EFFECT_ROW_H = 26;
	private static final int CHAT_BAR_OFFSET = 20;
	// The box width moves in 8 px buckets so right-anchored corners hold still while digit counts
	// fluctuate; shrinking also waits for a full two-bucket drop (lazy-shrink hysteresis).
	private static final int BOX_W_SNAP = 8;
	private static final int BOX_W_SHRINK = 2 * BOX_W_SNAP;
	// Per-sparkline-column scratch; far wider than any plausible HUD text, clamped on use.
	private static final int MAX_SPARK_COLS = 512;

	private static final int LINES = 5;
	private static final int[] MAX_SEGS = {1, 3, 3, 1, 1};
	private static final String[][] SEGS = new String[LINES][];
	private static final int[][] SEG_COLORS = new int[LINES][];
	private static final int[][] SEG_W = new int[LINES][];
	private static final int[] SEG_COUNT = new int[LINES];
	private static final float[] FRAME_MS = new float[GRAPH_BARS];
	private static final int[] COL_H = new int[MAX_SPARK_COLS];
	private static final int[] COL_COLOR = new int[MAX_SPARK_COLS];

	private static final StringBuilder HUD_SB = new StringBuilder(64);
	private static Language templateLang;
	private static String[] tplFps, tplOnePct, tplPtOnePct, tplMedian, tplP99, tplJitter, tplHitches, tplCulling;
	private static String cachedSeg0Version, cachedSeg0Backend;
	private static int lastAvgFpsInt = Integer.MIN_VALUE;
	private static int lastOnePctInt = Integer.MIN_VALUE;
	private static int lastPtOnePctInt = Integer.MIN_VALUE;
	private static boolean lastHasPtOnePct;
	private static int lastMedianCenti = Integer.MIN_VALUE;
	private static int lastP99Centi = Integer.MIN_VALUE;
	private static String lastJitterVal;
	private static String lastHitchVal;
	private static int lastCullVis = Integer.MIN_VALUE;
	private static int lastCullEnt = Integer.MIN_VALUE;
	private static int lastCullBe = Integer.MIN_VALUE;
	private static boolean lastNoSamples;
	private static int lastFallbackFpsVal = Integer.MIN_VALUE;

	private static String version = "";
	private static long cachedTextAtNs;
	private static long lastRenderNs;
	private static int boxWidth;
	private static int cachedTargetFps;
	private static float cachedBudgetMs;
	private static float heldGraphPeakMs;
	private static String cachedPeakLabel = "";
	private static int cachedPeakLabelTenths = -1;
	private static int cachedPeakLabelW;
	private static FrameMetrics.Snapshot lastSnapshot;
	private static int lastSnapshotFps = -1;
	private static int lastTargetFps = -1;
	private static int lastVisSections = Integer.MIN_VALUE;
	private static int lastOccEntities = Integer.MIN_VALUE;
	private static int lastOccBlockEntities = Integer.MIN_VALUE;
	private static String lastBackend = "";
	private static Font measuredFont;
	private static int cachedTextW;
	private static int cachedTextH;
	private static int cachedLineH;
	private static int cachedSegGap;

	static {
		for (int i = 0; i < LINES; i++) {
			SEGS[i] = new String[MAX_SEGS[i]];
			SEG_COLORS[i] = new int[MAX_SEGS[i]];
			SEG_W[i] = new int[MAX_SEGS[i]];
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
		double dtSec = lastRenderNs == 0L ? 0.0 : Math.max(0.0, Math.min(0.25, (now - lastRenderNs) * 1.0e-9));
		lastRenderNs = now;

		Font font = mc.font;
		// The zero count covers startup before the interval has elapsed at least once.
		if (SEG_COUNT[0] == 0 || now - cachedTextAtNs >= TEXT_REFRESH_INTERVAL_NS) {
			if (refreshLines(mc) || measuredFont != font) {
				measureLines(font);
			}
			// Stamp only after a successful refresh so a throwing refresh is retried next frame.
			cachedTextAtNs = now;
		} else if (measuredFont != font) {
			measureLines(font);
		}

		int lineH = cachedLineH;
		boolean graph = cfg.diagnosticsHudGraph;
		boxWidth = snappedBoxWidth(cachedTextW, boxWidth);
		int boxW = boxWidth;
		int boxH = cachedTextH + PAD * 2 - 1 + (graph ? GRAPH_GAP + GRAPH_H : 0);

		EphemeraConfig.DiagnosticsHudCorner corner = cfg.diagnosticsHudCorner;
		boolean left = corner == EphemeraConfig.DiagnosticsHudCorner.TOP_LEFT
			|| corner == EphemeraConfig.DiagnosticsHudCorner.BOTTOM_LEFT;
		boolean top = corner == EphemeraConfig.DiagnosticsHudCorner.TOP_LEFT
			|| corner == EphemeraConfig.DiagnosticsHudCorner.TOP_RIGHT;
		int yShift = cornerOffsetY(corner, mc);
		float scale = effectiveScale(cfg.diagnosticsHudScale, mc.getWindow().getGuiScale());
		int drawW = Math.round(boxW * scale);
		int drawH = Math.round(boxH * scale);
		int x = left ? MARGIN : Math.max(0, g.guiWidth() - MARGIN - drawW);
		int y = top
			? Math.min(Math.max(0, g.guiHeight() - MARGIN - drawH), MARGIN + yShift)
			: Math.max(MARGIN, g.guiHeight() - MARGIN - drawH - yShift);

		if (scale < 0.999f) {
			g.pose().pushMatrix();
			try {
				g.pose().translate(x, y);
				g.pose().scale(scale, scale);
				drawCard(g, font, 0, 0, boxW, boxH, lineH, cachedSegGap, graph, dtSec);
			} finally {
				g.pose().popMatrix();
			}
		} else {
			drawCard(g, font, x, y, boxW, boxH, lineH, cachedSegGap, graph, dtSec);
		}
	}

	private static void drawCard(GuiGraphicsExtractor g, Font font, int x, int y, int boxW, int boxH,
		int lineH, int segGap, boolean graph, double dtSec) {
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
				if (j > 0) {
					textX += segGap;
				}
				g.text(font, SEGS[i][j], textX, ty, SEG_COLORS[i][j], true);
				textX += SEG_W[i][j];
			}
			ty += lineH;
		}
		if (dividerY > 0) {
			g.fill(x + 1 + ACCENT_W, dividerY, x + boxW - 1, dividerY + 1, UiTheme.DIVIDER);
		}
		if (graph) {
			drawSparkline(g, font, x + padX, ty + GRAPH_GAP, boxW - padX - PAD, dtSec);
		}
	}

	/**
	 * Effective HUD scale snapped to an integer physical pixel ratio so bitmap font glyphs stay
	 * crisp at every GUI scale. {@code AUTO} targets GUI-scale-2 physical size (clamped to 0.5..1.0).
	 */
	static float effectiveScale(EphemeraConfig.DiagnosticsHudScale mode, int guiScale) {
		int gs = Math.max(1, guiScale);
		EphemeraConfig.DiagnosticsHudScale m = mode != null ? mode : EphemeraConfig.DiagnosticsHudScale.AUTO;
		float nominal = switch (m) {
			case AUTO -> Math.max(0.5f, Math.min(1.0f, 2.0f / gs));
			case X0_5 -> 0.5f;
			case X0_75 -> 0.75f;
			case X1 -> 1.0f;
		};
		int snapped = Math.max(1, Math.round(gs * nominal));
		return Math.min(1.0f, (float) snapped / gs);
	}

	private static void measureLines(Font font) {
		int lineH = font.lineHeight + 1;
		int segGap = font.width("  ");
		int width = 0;
		int textH = 0;
		for (int i = 0; i < LINES; i++) {
			int segs = SEG_COUNT[i];
			if (segs == 0) {
				continue;
			}
			int lineW = 0;
			for (int j = 0; j < segs; j++) {
				int sw = font.width(SEGS[i][j]);
				SEG_W[i][j] = sw;
				lineW += sw + (j > 0 ? segGap : 0);
			}
			if (i == 0) {
				lineW += LOGO_SIZE + LOGO_GAP;
			}
			width = Math.max(width, lineW);
			textH += lineH;
		}
		measuredFont = font;
		cachedLineH = lineH;
		cachedSegGap = segGap;
		cachedTextW = width;
		cachedTextH = textH;
		cachedPeakLabelTenths = -1;
	}

	private static int cornerOffsetY(EphemeraConfig.DiagnosticsHudCorner corner, Minecraft mc) {
		boolean hasBeneficial = false;
		boolean hasHarmful = false;
		if (corner == EphemeraConfig.DiagnosticsHudCorner.TOP_RIGHT && mc.player != null) {
			var effects = mc.player.getActiveEffects();
			if (!effects.isEmpty()) {
				for (MobEffectInstance effect : effects) {
					if (!effect.showIcon()) {
						continue;
					}
					if (effect.getEffect().value().isBeneficial()) {
						hasBeneficial = true;
					} else {
						hasHarmful = true;
					}
					if (hasBeneficial && hasHarmful) {
						break;
					}
				}
			}
		}
		boolean chatOpen = corner == EphemeraConfig.DiagnosticsHudCorner.BOTTOM_LEFT && mc.gui.screen() instanceof ChatScreen;
		return cornerOffsetY(corner, hasBeneficial, hasHarmful, chatOpen);
	}

	/**
	 * Vertical avoidance offset for HUD corners that can overlap vanilla UI: drops below active
	 * status-effect icon rows in {@code TOP_RIGHT} and lifts above the open chat bar in
	 * {@code BOTTOM_LEFT}.
	 */
	static int cornerOffsetY(EphemeraConfig.DiagnosticsHudCorner corner, boolean hasBeneficialEffect,
		boolean hasHarmfulEffect, boolean chatOpen) {
		if (corner == EphemeraConfig.DiagnosticsHudCorner.TOP_RIGHT) {
			if (hasHarmfulEffect) {
				return EFFECT_ROW_H * 2;
			}
			return hasBeneficialEffect ? EFFECT_ROW_H : 0;
		}
		if (corner == EphemeraConfig.DiagnosticsHudCorner.BOTTOM_LEFT && chatOpen) {
			return CHAT_BAR_OFFSET;
		}
		return 0;
	}

	/** Refreshes formatted HUD lines only when any underlying metric actually changed; returns true if rebuilt. */
	private static boolean refreshLines(Minecraft mc) {
		EphemeraConfig cfg = VisualsRuntime.cfg();
		FrameMetrics.Snapshot s = VisualsDiagnostics.snapshot();
		int targetFps = VisualsDiagnostics.targetFps(mc);
		cachedTargetFps = targetFps;
		cachedBudgetMs = targetFps > 0 ? 1000.0f / targetFps : 0.0f;
		boolean versionResolvedNow = false;
		if (version.isEmpty()) {
			// Resolved once; retrying until the API registers is free because an unresolved
			// version stays empty and re-checks on the next 10 Hz refresh.
			Optional<EphemeraApi.Service> api = EphemeraApi.get();
			if (api.isPresent()) {
				String v = api.get().version();
				if (v != null && !v.isEmpty()) {
					version = v;
					versionResolvedNow = true;
				}
			}
		}
		String backend = VisualsDiagnostics.backendName();
		int visSections = VisualsDiagnostics.cullingStat(
			"LevelExtractorCullingMixin", cfg.diagnosticsHudOverlay, EphemeraVisibilityProvider::visibleSectionCount);
		int occEntities = VisualsDiagnostics.cullingStat(
			"EntityOcclusionMixin", cfg.entityOcclusionCulling, EphemeraVisibilityProvider::occludedEntityCount);
		int occBlockEntities = VisualsDiagnostics.cullingStat(
			"BlockEntityOcclusionMixin", cfg.blockEntityOcclusionCulling, EphemeraVisibilityProvider::occludedBlockEntityCount);
		int fallbackFps = s.samples() == 0 ? mc.getFps() : -1;

		if (SEG_COUNT[0] != 0 && !versionResolvedNow && s == lastSnapshot && fallbackFps == lastSnapshotFps
			&& targetFps == lastTargetFps && visSections == lastVisSections
			&& occEntities == lastOccEntities && occBlockEntities == lastOccBlockEntities
			&& backend.equals(lastBackend) && templateLang == Language.getInstance()) {
			return false;
		}
		lastSnapshot = s;
		lastSnapshotFps = fallbackFps;
		lastTargetFps = targetFps;
		lastVisSections = visSections;
		lastOccEntities = occEntities;
		lastOccBlockEntities = occBlockEntities;
		lastBackend = backend;

		var hitches = VisualsDiagnostics.gameplayHitches();
		String hitchText = hitches == null ? null : VisualsDiagnostics.hitchText();
		formatHudSegments(s, fallbackFps, version, backend, cachedTargetFps, cachedBudgetMs,
			s.samples() == 0 ? null : VisualsDiagnostics.inputJitter(),
			hitches != null && hitches.count() > 0, hitchText, visSections, occEntities, occBlockEntities);
		return true;
	}

	/** Populates HUD segment strings with language-cached templates and primitive dirty checks (zero Formatter/Component churn). */
	static void formatHudSegments(FrameMetrics.Snapshot s, int fallbackFps, String versionStr, String backend,
		int targetFps, float budgetMs, String jitter, boolean hasHitches, String hitchText,
		int visSections, int occEntities, int occBlockEntities) {
		Language lang = Language.getInstance();
		boolean langChanged = templateLang != lang;
		if (langChanged) {
			templateLang = lang;
			tplFps = splitTemplate(lang, "ephemera.hud.fps", 1);
			tplOnePct = splitTemplate(lang, "ephemera.hud.onePercentLow", 1);
			tplPtOnePct = splitTemplate(lang, "ephemera.hud.pointOnePercentLow", 1);
			tplMedian = splitTemplate(lang, "ephemera.hud.medianMs", 1);
			tplP99 = splitTemplate(lang, "ephemera.hud.p99Ms", 1);
			tplJitter = splitTemplate(lang, "ephemera.hud.inputJitter", 1);
			tplHitches = splitTemplate(lang, "ephemera.hud.hitches", 1);
			tplCulling = splitTemplate(lang, "ephemera.hud.culling", 3);
			lastAvgFpsInt = lastOnePctInt = lastPtOnePctInt = Integer.MIN_VALUE;
			lastMedianCenti = lastP99Centi = Integer.MIN_VALUE;
			lastFallbackFpsVal = Integer.MIN_VALUE;
			lastJitterVal = null;
			lastHitchVal = null;
			lastCullVis = lastCullEnt = lastCullBe = Integer.MIN_VALUE;
		}

		// The version is empty until the API registers, so collapse the gap instead of printing one.
		if (SEG_COUNT[0] == 0 || !versionStr.equals(cachedSeg0Version) || !backend.equals(cachedSeg0Backend)) {
			cachedSeg0Version = versionStr;
			cachedSeg0Backend = backend;
			HUD_SB.setLength(0);
			HUD_SB.append("Ephemera ");
			if (!versionStr.isEmpty()) HUD_SB.append(versionStr).append(' ');
			HUD_SB.append(' ').append(backend);
			setSeg(0, HUD_SB.toString(), UiTheme.TEXT);
		}
		if (s.samples() == 0) {
			if (!lastNoSamples || fallbackFps != lastFallbackFpsVal) {
				lastNoSamples = true;
				lastFallbackFpsVal = fallbackFps;
				setSeg(1, formatIntTemplate("ephemera.hud.fps", tplFps, fallbackFps), UiTheme.TEXT);
				setSeg(2, "...", UiTheme.TEXT);
			}
		} else {
			boolean modeSwitched = lastNoSamples;
			lastNoSamples = false;
			int avgFps = (int) Math.round(s.avgFps());
			if (modeSwitched || avgFps != lastAvgFpsInt || SEGS[1][0] == null) {
				lastAvgFpsInt = avgFps;
				set(1, 0, formatIntTemplate("ephemera.hud.fps", tplFps, avgFps), UiTheme.TEXT);
			} else {
				SEG_COLORS[1][0] = UiTheme.TEXT;
			}
			int onePct = (int) Math.round(s.onePercentLowFps());
			int onePctColor = UiTheme.lowFpsColor(s.onePercentLowFps(), targetFps, UiTheme.TEXT);
			if (modeSwitched || onePct != lastOnePctInt || SEGS[1][1] == null) {
				lastOnePctInt = onePct;
				set(1, 1, formatIntTemplate("ephemera.hud.onePercentLow", tplOnePct, onePct), onePctColor);
			} else {
				SEG_COLORS[1][1] = onePctColor;
			}
			boolean hasPt1 = s.hasPointOnePercentLow();
			int pt1 = hasPt1 ? (int) Math.round(s.pointOnePercentLowFps()) : -1;
			int pt1Color = UiTheme.lowFpsColor(s.pointOnePercentLowFps(), targetFps, UiTheme.TEXT);
			if (modeSwitched || hasPt1 != lastHasPtOnePct || pt1 != lastPtOnePctInt || SEGS[1][2] == null) {
				lastHasPtOnePct = hasPt1;
				lastPtOnePctInt = pt1;
				String seg = hasPt1
					? formatIntTemplate("ephemera.hud.pointOnePercentLow", tplPtOnePct, pt1)
					: formatStrTemplate("ephemera.hud.pointOnePercentLow", tplPtOnePct, "...");
				set(1, 2, seg, pt1Color);
			} else {
				SEG_COLORS[1][2] = pt1Color;
			}
			SEG_COUNT[1] = 3;

			int medCenti = (int) Math.round(s.medianMs() * 100.0);
			if (modeSwitched || medCenti != lastMedianCenti || SEGS[2][0] == null) {
				lastMedianCenti = medCenti;
				set(2, 0, formatFixed2Template("ephemera.hud.medianMs", tplMedian, medCenti), UiTheme.TEXT);
			} else {
				SEG_COLORS[2][0] = UiTheme.TEXT;
			}
			int p99Centi = (int) Math.round(s.p99Ms() * 100.0);
			int p99Color = UiTheme.frameTimeColor((float) s.p99Ms(), budgetMs);
			if (modeSwitched || p99Centi != lastP99Centi || SEGS[2][1] == null) {
				lastP99Centi = p99Centi;
				set(2, 1, formatFixed2Template("ephemera.hud.p99Ms", tplP99, p99Centi), p99Color);
			} else {
				SEG_COLORS[2][1] = p99Color;
			}
			if (jitter != null) {
				if (modeSwitched || !jitter.equals(lastJitterVal) || SEGS[2][2] == null) {
					lastJitterVal = jitter;
					set(2, 2, formatStrTemplate("ephemera.hud.inputJitter", tplJitter, jitter), UiTheme.TEXT_DIM);
				} else {
					SEG_COLORS[2][2] = UiTheme.TEXT_DIM;
				}
				SEG_COUNT[2] = 3;
			} else {
				lastJitterVal = null;
				SEG_COUNT[2] = 2;
			}
		}
		int hitchColor = hasHitches ? UiTheme.WARN : UiTheme.TEXT_DIM;
		if (hitchText == null) {
			lastHitchVal = null;
			setSeg(3, "", hitchColor);
		} else if (!hitchText.equals(lastHitchVal) || SEGS[3][0] == null) {
			lastHitchVal = hitchText;
			setSeg(3, formatStrTemplate("ephemera.hud.hitches", tplHitches, hitchText), hitchColor);
		} else {
			SEG_COLORS[3][0] = hitchColor;
		}
		if (visSections >= 0 || occEntities >= 0 || occBlockEntities >= 0) {
			if (visSections != lastCullVis || occEntities != lastCullEnt || occBlockEntities != lastCullBe || SEG_COUNT[4] == 0) {
				lastCullVis = visSections;
				lastCullEnt = occEntities;
				lastCullBe = occBlockEntities;
				setSeg(4, formatCullingTemplate(tplCulling, visSections, occEntities, occBlockEntities), UiTheme.TEXT_DIM);
			}
		} else {
			SEG_COUNT[4] = 0;
		}
	}

	private static String[] splitTemplate(Language lang, String key, int expectedArgs) {
		String raw = lang.getOrDefault(key);
		String[] parts = new String[expectedArgs + 1];
		StringBuilder cur = new StringBuilder(raw.length());
		int arg = 0;
		for (int i = 0, n = raw.length(); i < n; i++) {
			char ch = raw.charAt(i);
			if (ch == '%' && i + 1 < n) {
				char next = raw.charAt(i + 1);
				if (next == '%') {
					cur.append('%');
					i++;
					continue;
				}
				if (next == 's' && arg < expectedArgs) {
					parts[arg++] = cur.toString();
					cur.setLength(0);
					i++;
					continue;
				}
				return null;
			}
			cur.append(ch);
		}
		if (arg == 0 && raw.indexOf('%') < 0) {
			return new String[]{raw};
		}
		if (arg != expectedArgs) return null;
		parts[expectedArgs] = cur.toString();
		return parts;
	}

	private static String formatIntTemplate(String key, String[] parts, int value) {
		if (parts == null) return hudText(key, value);
		if (parts.length == 1) return parts[0];
		HUD_SB.setLength(0);
		HUD_SB.append(parts[0]).append(value).append(parts[1]);
		return HUD_SB.toString();
	}

	private static String formatStrTemplate(String key, String[] parts, String value) {
		if (parts == null) return hudText(key, value);
		if (parts.length == 1) return parts[0];
		HUD_SB.setLength(0);
		HUD_SB.append(parts[0]).append(value).append(parts[1]);
		return HUD_SB.toString();
	}

	private static String formatFixed2Template(String key, String[] parts, int centis) {
		if (parts == null) {
			HUD_SB.setLength(0);
			appendFixed2(HUD_SB, centis);
			return hudText(key, HUD_SB.toString());
		}
		if (parts.length == 1) return parts[0];
		HUD_SB.setLength(0);
		HUD_SB.append(parts[0]);
		appendFixed2(HUD_SB, centis);
		HUD_SB.append(parts[1]);
		return HUD_SB.toString();
	}

	private static String formatCullingTemplate(String[] parts, int a, int b, int c) {
		if (parts == null) return hudText("ephemera.hud.culling", formatStat(a), formatStat(b), formatStat(c));
		if (parts.length == 1) return parts[0];
		HUD_SB.setLength(0);
		HUD_SB.append(parts[0]);
		appendStat(HUD_SB, a);
		HUD_SB.append(parts[1]);
		appendStat(HUD_SB, b);
		HUD_SB.append(parts[2]);
		appendStat(HUD_SB, c);
		HUD_SB.append(parts[3]);
		return HUD_SB.toString();
	}

	private static void appendStat(StringBuilder sb, int value) {
		if (value < 0) sb.append('–');
		else sb.append(value);
	}

	private static void appendFixed2(StringBuilder sb, int centis) {
		if (centis < 0) {
			sb.append('-');
			centis = -centis;
		}
		int whole = centis / 100;
		int frac = centis % 100;
		sb.append(whole).append('.');
		if (frac < 10) sb.append('0');
		sb.append(frac);
	}

	private static String hudText(String key, Object... args) {
		return Component.translatable(key, args).getString();
	}

	static String formatStat(int value) {
		return value < 0 ? "–" : Integer.toString(value);
	}

	/** Live unfilled frametime point-line trace in a sunken trough, over target or 120/60 FPS hairlines. */
	private static void drawSparkline(GuiGraphicsExtractor g, Font font, int gx, int gy, int gw, double dtSec) {
		int n = VisualsDiagnostics.copyRecentFrameMs(FRAME_MS, GRAPH_BARS);
		// The 1 px trough border leaves a 2 px-wider interior; nothing to plot inside a thinner strip.
		int columns = Math.min(gw - 2, COL_H.length);
		if (n <= 0 || columns <= 0) {
			return;
		}
		float budgetMs = cachedBudgetMs;
		float floorMs = budgetMs > 0f ? Math.max(WARN_MS, budgetMs * FrameBudget.WARN_MULTIPLIER) : WARN_MS;
		float rawPeak = floorMs;
		for (int i = 0; i < n; i++) {
			if (FRAME_MS[i] > rawPeak) {
				rawPeak = FRAME_MS[i];
			}
		}
		heldGraphPeakMs = FrameBudget.heldPeakMs(heldGraphPeakMs, rawPeak, dtSec, floorMs, MAX_GRAPH_CEIL_MS);
		float peak = heldGraphPeakMs;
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
		// Coalesce horizontal runs with identical y and color so steady frames draw ~10 quads instead of ~150.
		int prevY = -1;
		int prevColor = 0;
		int runStart = -1;
		int runY = -1;
		int runColor = 0;
		for (int x = 0; x < painted; x++) {
			int h = COL_H[x];
			if (h <= 0) {
				if (runStart >= 0) {
					g.fill(gx + 1 + runStart, runY, gx + 1 + x, runY + 1, runColor);
					runStart = -1;
				}
				prevY = -1;
				continue;
			}
			int y = bottom - h;
			int color = COL_COLOR[x];
			if (prevY >= 0 && y != prevY) {
				if (runStart >= 0) {
					g.fill(gx + 1 + runStart, runY, gx + 1 + x, runY + 1, runColor);
					runStart = -1;
				}
				int topY = Math.min(y, prevY);
				int botY = Math.max(y, prevY);
				int edgeColor = UiTheme.withAlpha(y < prevY ? color : prevColor, 0.72);
				g.fill(gx + 1 + x, topY, gx + 2 + x, botY + 1, edgeColor);
			}
			if (runStart >= 0 && y == runY && color == runColor) {
				// Extend current horizontal run.
			} else {
				if (runStart >= 0) {
					g.fill(gx + 1 + runStart, runY, gx + 1 + x, runY + 1, runColor);
				}
				runStart = x;
				runY = y;
				runColor = color;
			}
			prevY = y;
			prevColor = color;
		}
		if (runStart >= 0) {
			g.fill(gx + 1 + runStart, runY, gx + 1 + painted, runY + 1, runColor);
		}
		// Subtle top-right peak readout (ms) inside the graph when wide enough.
		if (gw >= PEAK_LABEL_MIN_W && innerH >= font.lineHeight + 2) {
			int tenths = Math.round(peak * 10.0f);
			if (tenths != cachedPeakLabelTenths) {
				cachedPeakLabelTenths = tenths;
				cachedPeakLabel = (tenths / 10) + "." + (tenths % 10);
				cachedPeakLabelW = font.width(cachedPeakLabel);
			}
			g.text(font, cachedPeakLabel, gx + gw - 2 - cachedPeakLabelW, gy + 2, UiTheme.TEXT_FAINT, false);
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
