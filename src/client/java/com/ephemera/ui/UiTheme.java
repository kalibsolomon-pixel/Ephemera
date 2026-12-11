package com.ephemera.ui;

import com.ephemera.core.diagnostics.FrameBudget;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;

/** Flat monotone gray-and-black palette shared by the settings screen and the diagnostics HUD (ARGB). */
final class UiTheme {
	/** Light scrim over vanilla's blurred menu background; the panels carry their own translucency. */
	static final int BACKDROP = 0x50000000;
	/** Translucent black panels in the Reese's Sodium Options style: idle rows, buttons, rail headers, hover. */
	static final int ROW = 0x40000000;
	static final int PANEL = 0x90000000;
	static final int PANEL_HEADER = 0xBE000000;
	static final int PANEL_HOVER = 0xE0000000;
	static final int SCROLLBAR = 0xFFAAAAAA;
	/** Opaque so the rows the description box covers do not read through it. */
	static final int TOOLTIP_BACK = 0xFF0C0C0C;
	static final int TOOLTIP_BORDER = 0xFF7A7A7A;
	static final int SURFACE_HOVER = 0xF0242424;
	static final int SURFACE_SUNKEN = 0xFF0C0C0C;
	static final int BORDER = 0xFF2E2E2E;
	static final int TRACK = 0xFF303030;
	static final int TICK = 0xFF4C4C4C;
	/** Dark gray fill for active controls (switch on, selected segment, primary button). */
	static final int ACCENT = 0xFF4A4A4A;
	static final int ACCENT_HOVER = 0xFF5C5C5C;
	/** Crisp light-gray accent for thin 1-2 px lines (focus ring, rail indicator, pips, HUD spine). */
	static final int ACCENT_LINE = 0xFFD0D0D0;
	/** Translucent neutral wash behind selected rail tabs. */
	static final int ACCENT_SOFT = 0x1EFFFFFF;
	/** Crisp white highlight for search matches and tab counts. */
	static final int ACCENT_TEXT = 0xFFFFFFFF;
	/** Text and knobs drawn on an {@link #ACCENT} fill. */
	static final int ON_ACCENT = 0xFFF2F2F2;
	static final int SLIDER_FILL = 0xFF808080;
	static final int SLIDER_FILL_HOVER = 0xFF9C9C9C;
	/** Faint rule between flush option rows. */
	static final int DIVIDER = 0x14FFFFFF;
	/** Frame-time graph reference lines. */
	static final int GRID = 0x26FFFFFF;
	static final int KNOB = 0xFFF2F2F2;
	static final int TEXT = 0xFFF2F2F2;
	static final int TEXT_DIM = 0xFF9C9C9C;
	static final int TEXT_FAINT = 0xFF5E5E5E;
	static final int GOOD = 0xFF34D399;
	static final int WARN = 0xFFFBBF24;
	static final int BAD = 0xFFF87171;
	static final int HUD_BACK = 0x900A0A0A;
	static final int LOGO_BG = 0xFF000000;
	static final int LOGO_FG = 0xFFFFFFFF;

	/** Screen margin a cursor-anchored mini-tooltip always stays inside. */
	private static final int MINI_TIP_MARGIN = 4;
	/** Gap between the cursor and a mini-tooltip's top-left corner. */
	private static final int MINI_TIP_OFFSET_X = 8;
	private static final int MINI_TIP_OFFSET_Y = 12;

	private static final String ELLIPSIS = "...";

	private UiTheme() {}

	/** Filled square-cornered rectangle. */
	static void box(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
		g.fill(x, y, x + w, y + h, color);
	}

	/** One-pixel outline of a rectangle. */
	static void outline(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
		g.fill(x, y, x + w, y + 1, color);
		g.fill(x, y + h - 1, x + w, y + h, color);
		g.fill(x, y + 1, x + 1, y + h - 1, color);
		g.fill(x + w - 1, y + 1, x + w, y + h - 1, color);
	}

	/** {@code text} cut to {@code maxWidth} with a trailing ellipsis when it does not fit. */
	static String fit(Font font, String text, int maxWidth) {
		if (font.width(text) <= maxWidth) {
			return text;
		}
		int room = maxWidth - font.width(ELLIPSIS);
		if (room <= 0) {
			return "";
		}
		return font.plainSubstrByWidth(text, room).stripTrailing() + ELLIPSIS;
	}

	/** Translation of {@code key}, or {@code fallback} when the language file does not have it yet. */
	static Component tr(String key, String fallback) {
		return Language.getInstance().has(key) ? Component.translatable(key) : Component.literal(fallback);
	}

	/** Position of the first case-insensitive occurrence of {@code needle} at or after {@code from}, or -1. */
	static int indexOfIgnoreCase(String haystack, String needle, int from) {
		int n = needle.length();
		if (n == 0) {
			return -1;
		}
		for (int i = Math.max(0, from), last = haystack.length() - n; i <= last; i++) {
			if (haystack.regionMatches(true, i, needle, 0, n)) {
				return i;
			}
		}
		return -1;
	}

	/** Bar color for one frame time (uncapped legacy 120 / 60 FPS thresholds). */
	static int frameTimeColor(float ms) {
		return frameTimeColor(ms, 0.0f);
	}

	/** Bar color for one frame time against an active frame budget ({@code <= 0} uses legacy 120/60 bands). */
	static int frameTimeColor(float ms, float budgetMs) {
		return bandColor(FrameBudget.frameTimeBand(ms, budgetMs));
	}

	/** Health color for 1% / 0.1% low FPS against an active target FPS ({@code <= 0} uses legacy 60/30 bands). */
	static int lowFpsColor(double lowFps, int targetFps, int zeroColor) {
		if (!Double.isFinite(lowFps) || lowFps <= 0.0) {
			return zeroColor;
		}
		return bandColor(FrameBudget.lowFpsBand(lowFps, targetFps));
	}

	private static int bandColor(FrameBudget.Band band) {
		return switch (band) {
			case GOOD -> GOOD;
			case WARN -> WARN;
			case BAD -> BAD;
		};
	}

	/**
	 * Top of a popup of height {@code boxH} attached to an anchor spanning {@code anchorTop} to
	 * {@code anchorBottom}: below it when that fits inside {@code areaTop..areaBottom}, else above,
	 * else on whichever side has more room; always clamped to {@code [4, screenH - boxH - 4]}.
	 */
	static int popupY(int anchorTop, int anchorBottom, int boxH, int areaTop, int areaBottom, int screenH) {
		int below = areaBottom - anchorBottom;
		int above = anchorTop - areaTop;
		int y = boxH <= below || (boxH > above && below >= above) ? anchorBottom : anchorTop - boxH;
		return Math.max(4, Math.min(screenH - boxH - 4, y));
	}

	/**
	 * Top-left of a cursor-anchored mini-tooltip of size {@code boxW} x {@code boxH}, packed as
	 * {@code (x << 32) | y}: a small step right of and below the cursor, flipped left of the cursor
	 * when that would leave the screen and the left side has room, and always clamped inside a
	 * {@link #MINI_TIP_MARGIN} px margin on every side.
	 */
	static long miniTooltipPos(int mouseX, int mouseY, int boxW, int boxH, int screenW, int screenH) {
		int x = mouseX + MINI_TIP_OFFSET_X;
		if (x + boxW > screenW - MINI_TIP_MARGIN && mouseX - boxW - MINI_TIP_OFFSET_X >= MINI_TIP_MARGIN) {
			x = mouseX - boxW - MINI_TIP_OFFSET_X;
		}
		x = Math.max(MINI_TIP_MARGIN, Math.min(screenW - boxW - MINI_TIP_MARGIN, x));
		int y = mouseY + MINI_TIP_OFFSET_Y;
		if (y + boxH > screenH - MINI_TIP_MARGIN) {
			y = mouseY - boxH - MINI_TIP_MARGIN;
		}
		y = Math.max(MINI_TIP_MARGIN, Math.min(screenH - boxH - MINI_TIP_MARGIN, y));
		return ((long) x << 32) | (y & 0xFFFFFFFFL);
	}

	/** Moves {@code current} toward {@code target}, framerate-independently, snapping within half a pixel. */
	static double approach(double current, double target, double dtSeconds) {
		return approach(current, target, dtSeconds, 0.5);
	}

	/** {@link #approach(double, double, double)} with a custom snap distance for 0..1 animation blends. */
	static double approach(double current, double target, double dtSeconds, double epsilon) {
		double next = current + (target - current) * (1.0 - Math.exp(-dtSeconds * 18.0));
		return Math.abs(target - next) < epsilon ? target : next;
	}

	/** Channel-wise ARGB blend of {@code fromArgb} to {@code toArgb} at {@code t} in 0..1 (clamped). */
	static int lerpColor(int fromArgb, int toArgb, double t) {
		t = Math.max(0.0, Math.min(1.0, t));
		int a = lerpChannel(fromArgb >>> 24, toArgb >>> 24, t);
		int r = lerpChannel(fromArgb >>> 16 & 0xFF, toArgb >>> 16 & 0xFF, t);
		int gr = lerpChannel(fromArgb >>> 8 & 0xFF, toArgb >>> 8 & 0xFF, t);
		int b = lerpChannel(fromArgb & 0xFF, toArgb & 0xFF, t);
		return a << 24 | r << 16 | gr << 8 | b;
	}

	private static int lerpChannel(int from, int to, double t) {
		return (int) Math.round(from + (to - from) * t);
	}

	/** {@code argb} with its alpha channel scaled by {@code factor} in 0..1 (clamped). */
	static int withAlpha(int argb, double factor) {
		int a = (int) Math.round((argb >>> 24) * Math.max(0.0, Math.min(1.0, factor)));
		return a << 24 | argb & 0x00FFFFFF;
	}

	/** Vertical text offset that centers one line in a box of height {@code h}. */
	static int centerY(Font font, int y, int h) {
		return y + (h - font.lineHeight) / 2 + 1;
	}

	/**
	 * Draws the minimalist Ephemera stylized "E" badge matching {@code assets/ephemera/icon.png}:
	 * plain black square with crisp white spine, top/bottom bars, and detached middle bar.
	 */
	static void drawLogo(GuiGraphicsExtractor g, int x, int y, int size) {
		if (size < 7) {
			return;
		}
		g.fill(x, y, x + size, y + size, LOGO_BG);

		int pad = Math.max(2, size / 5);
		int inner = size - pad * 2;
		int barH = Math.max(1, inner / 5);
		int spineW = Math.max(1, inner / 4);
		int ix = x + pad;
		int iy = y + pad;
		int bottomY = y + size - pad - barH;
		int midY = y + (size - barH) / 2;

		// Left vertical spine
		g.fill(ix, iy, ix + spineW, y + size - pad, LOGO_FG);
		// Top bar with subtle angled tip
		g.fill(ix, iy, ix + inner, iy + barH, LOGO_FG);
		if (barH >= 2) {
			g.fill(ix + inner - 1, iy + barH - 1, ix + inner, iy + barH, LOGO_BG);
		}
		// Detached middle bar
		int midGap = size >= 14 ? 2 : 1;
		int midRight = ix + inner - Math.max(1, inner / 8);
		g.fill(ix + spineW + midGap, midY, Math.max(ix + spineW + midGap + 1, midRight), midY + barH, LOGO_FG);
		// Bottom bar with subtle angled tip
		g.fill(ix, bottomY, ix + inner, bottomY + barH, LOGO_FG);
		if (barH >= 2) {
			g.fill(ix + inner - 1, bottomY + barH - 1, ix + inner, bottomY + barH, LOGO_BG);
		}
	}

	/**
	 * Draws the crisp 7x7 pixel-art magnifying glass of the search bar: a 5 px ring with a thick
	 * diagonal handle stepping off its bottom-right corner.
	 */
	static void drawSearchIcon(GuiGraphicsExtractor g, int x, int y, int color) {
		g.fill(x + 1, y, x + 4, y + 1, color);      // ring top
		g.fill(x, y + 1, x + 1, y + 4, color);      // ring left
		g.fill(x + 4, y + 1, x + 5, y + 4, color);  // ring right
		g.fill(x + 1, y + 4, x + 4, y + 5, color);  // ring bottom
		g.fill(x + 4, y + 4, x + 5, y + 5, color);  // handle joins the ring's corner
		g.fill(x + 4, y + 5, x + 6, y + 6, color);  // handle, thick diagonal
		g.fill(x + 5, y + 6, x + 7, y + 7, color);  // handle tip at the corner
	}

	/** One-pixel integer Bresenham line between {@code (x0, y0)} and {@code (x1, y1)} inclusive. */
	static void drawLine(GuiGraphicsExtractor g, int x0, int y0, int x1, int y1, int color) {
		if (y0 == y1) {
			g.fill(Math.min(x0, x1), y0, Math.max(x0, x1) + 1, y0 + 1, color);
			return;
		}
		if (x0 == x1) {
			g.fill(x0, Math.min(y0, y1), x0 + 1, Math.max(y0, y1) + 1, color);
			return;
		}
		int dx = Math.abs(x1 - x0);
		int dy = -Math.abs(y1 - y0);
		int sx = x0 < x1 ? 1 : -1;
		int sy = y0 < y1 ? 1 : -1;
		int err = dx + dy;
		int x = x0;
		int y = y0;
		while (true) {
			g.fill(x, y, x + 1, y + 1, color);
			if (x == x1 && y == y1) {
				break;
			}
			int e2 = 2 * err;
			if (e2 >= dy) {
				err += dy;
				x += sx;
			}
			if (e2 <= dx) {
				err += dx;
				y += sy;
			}
		}
	}
}
