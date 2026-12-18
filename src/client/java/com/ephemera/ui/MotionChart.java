package com.ephemera.ui;

import static com.ephemera.ui.VideoPalette.colors;

import com.ephemera.core.diagnostics.MotionTiming.Timeline;
import java.util.Locale;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/** Each pair of bars represents one frame, selected by its absolute timing difference. */
final class MotionChart {
	static final int HEIGHT = 80;
	private Timeline history;
	private int selected;
	private String frame, motion;

	void draw(GuiGraphicsExtractor g, Font font, int x, int y, int width, Timeline data, int mx, int my) {
		int left = x + 9;
		int w = width - 18;
		int top = y + 36;
		int bottom = y + HEIGHT - 8;
		int bin = data.largest();
		if (mx >= left && mx < left + w && my >= top && my < bottom) {
			int hover = ((mx - left + 1) * Timeline.BINS - 1) / w;
			if (data.pair(hover) != null) bin = hover;
		}
		if (history != data || selected != bin) {
			history = data;
			selected = bin;
			frame = String.format(Locale.ROOT, "%.2f ms", data.pair(bin).frameMs());
			motion = String.format(Locale.ROOT, "%.2f ms", data.pair(bin).motionMs());
		}
		UiTheme.box(g, x, y, width, HEIGHT, colors.sunken);
		label(g, font, left, y + 6, w, FRAME, frame, colors.marker);
		label(g, font, left, y + 19, w, MOTION, motion, UiTheme.WARN);
		double scale = (bottom - top) / data.scale();
		for (int i = 0; i < Timeline.BINS; i++) {
			var pair = data.pair(i);
			if (pair == null) continue;
			int a = left + i * w / Timeline.BINS;
			int b = left + (i + 1) * w / Timeline.BINS;
			int mid = (a + b) / 2;
			if (i == bin) g.fill(a, top - 3, b, bottom + 3, colors.track);
			int frameHeight = Math.max(1, (int) Math.round(pair.frameMs() * scale));
			int stepHeight = (int) Math.round(pair.motionMs() * scale);
			g.fill(a, bottom - frameHeight, mid, bottom, i == bin ? colors.marker : colors.action);
			if (stepHeight > 0) g.fill(mid, bottom - stepHeight, b, bottom, i == bin ? UiTheme.WARN : 0xFF986835);
			if (i == bin) g.fill(a, bottom + 2, b, bottom + 4, colors.onAction);
		}
	}

	private static final Component FRAME = Component.translatable("ephemera.chart.frame");
	private static final Component MOTION = Component.translatable("ephemera.chart.motion");

	private static void label(GuiGraphicsExtractor g, Font font, int x, int y, int width,
			Component label, String time, int color) {
		int available = width - font.width(time);
		g.text(font, UiTheme.fit(font, label.getString(), available - 4), x, y, color, false);
		g.text(font, time, x + available, y, color, false);
	}
}
