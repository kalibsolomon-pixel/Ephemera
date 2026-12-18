package com.ephemera.ui;

import static com.ephemera.ui.VideoPalette.colors;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

import java.util.Locale;

/** The selected frame budget and the nominal refresh interval, on one time scale. */
final class FrameIntervalPreview {
	static final int HEIGHT = 54;
	private int lastCap = -1;
	private int lastHz;
	private String capLabel, displayLabel, capTime, displayTime;

	static int barWidth(int rate, int other, int width) {
		if (rate <= 0) return 0;
		int slower = other > 0 ? Math.min(rate, other) : rate;
		return Math.max(1, Math.round(width * (float) slower / rate));
	}

	private static String period(int rate) {
		return String.format(Locale.ROOT, "%.2f ms", 1000.0 / rate);
	}

	void draw(GuiGraphicsExtractor g, Font font, int x, int y, int width, int cap, int hz) {
		if (lastCap != cap || lastHz != hz) {
			lastCap = cap;
			lastHz = hz;
			capLabel = cap > 0 ? Component.translatable("ephemera.interval.cap", cap).getString()
				: Component.translatable("options.framerateLimit.max").getString();
			displayLabel = Component.translatable("ephemera.interval.display", hz).getString();
			capTime = cap > 0 ? period(cap) : "";
			displayTime = period(hz);
		}
		UiTheme.box(g, x, y, width, HEIGHT, colors.sunken);
		int w = width - 18;
		drawBar(g, font, x + 9, y + 7, w, capLabel, capTime, barWidth(cap, hz, w), colors.marker);
		drawBar(g, font, x + 9, y + 30, w, displayLabel, displayTime, barWidth(hz, cap, w), colors.secondary);
	}

	private static void drawBar(GuiGraphicsExtractor g, Font font, int x, int y, int w,
			String label, String value, int length, int color) {
		int valueWidth = font.width(value);
		g.text(font, UiTheme.fit(font, label, w - valueWidth - 4), x, y, color, false);
		if (length > 0) {
			g.text(font, value, x + w - valueWidth, y, colors.text, false);
			UiTheme.box(g, x, y + 12, w, 3, colors.track);
			UiTheme.box(g, x, y + 12, length, 3, color);
		}
	}
}
