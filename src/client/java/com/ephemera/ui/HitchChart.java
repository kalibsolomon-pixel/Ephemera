package com.ephemera.ui;

import static com.ephemera.ui.VideoPalette.colors;

import com.ephemera.core.diagnostics.FrameHitches.Timeline;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

import java.util.Locale;

/** Frozen gameplay history for the Long Frames tooltip. Bar height is the slowest frame. */
final class HitchChart {
	static final int HEIGHT = 70;
	private static final int PLOT_TOP = 21;
	private static final int BASELINE = 53;
	private Timeline history;
	private int hovered;
	private String label;
	private String gcLabel;

	static int binAt(int pixel, int width) {
		if (pixel < 0 || pixel >= width) return -1;
		// Invert the integer-rounded left edges used for drawing.
		return ((pixel + 1) * Timeline.BINS - 1) / width;
	}

	void draw(GuiGraphicsExtractor g, Font font, int x, int y, int width, Timeline data, int mouseX, int mouseY) {
		int left = x + 9;
		int w = width - 18;
		int top = y + PLOT_TOP;
		int bottom = y + BASELINE;
		int bin = mouseY >= top && mouseY < bottom ? binAt(mouseX - left, w) : -1;
		if (history != data || bin != hovered) {
			history = data;
			hovered = bin;
			gcLabel = bin >= 0 ? data.withGc(bin) + " GC" : "GC";
			if (bin >= 0) {
				label = Component.translatable(data.count(bin) == 1 ? "ephemera.chart.one" : "ephemera.chart.bin",
					data.count(bin), ms(data.peakMs(bin))).getString();
			} else {
				label = data.maxMs() > 0
					? Component.translatable("ephemera.chart.peak", ms(data.maxMs())).getString()
					: Component.translatable("ephemera.chart.clear").getString();
			}
		}
		g.fill(x, y, x + width, y + HEIGHT, colors.raised);
		int legend = left + w - font.width(gcLabel);
		g.text(font, UiTheme.fit(font, label, legend - left - 12), left, y + 7, colors.text, false);
		g.fill(legend - 8, y + 9, legend - 4, y + 13, UiTheme.WARN);
		g.text(font, gcLabel, legend, y + 7, UiTheme.WARN, false);
		for (int i = 0; i <= 10; i++) {
			int px = left + i * (w - 1) / 10;
			g.fill(px, top, px + 1, bottom, colors.border);
		}
		for (int i = 0; i < Timeline.BINS; i++) {
			int px = left + i * w / Timeline.BINS;
			int end = left + (i + 1) * w / Timeline.BINS;
			if (i == bin) g.fill(px, top, end, bottom, colors.action);
			if (data.count(i) == 0) continue;
			float other = data.otherPeakMs(i);
			float gc = data.gcPeakMs(i);
			int mid = (px + end) / 2;
			if (other > 0) {
				int h = Math.max(2, Math.round((bottom - top) * other / data.maxMs()));
				g.fill(px, bottom - h, gc > 0 ? mid : end, bottom, colors.marker);
			}
			if (gc > 0) {
				int h = Math.max(2, Math.round((bottom - top) * gc / data.maxMs()));
				g.fill(other > 0 ? mid : px, bottom - h, end, bottom, UiTheme.WARN);
			}
		}
		g.fill(left, bottom, left + w, bottom + 1, colors.muted);
		g.text(font, "-10 s", left, bottom + 4, colors.secondary, false);
		g.text(font, "-5 s", left + (w - font.width("-5 s")) / 2, bottom + 4, colors.secondary, false);
		g.text(font, "0 s", left + w - font.width("0 s"), bottom + 4, colors.secondary, false);
	}

	private static String ms(float value) {
		return String.format(Locale.ROOT, "%.1f", value);
	}
}
