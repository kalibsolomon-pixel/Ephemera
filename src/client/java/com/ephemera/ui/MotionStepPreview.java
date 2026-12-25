package com.ephemera.ui;

import static com.ephemera.ui.VideoPalette.colors;

import com.ephemera.core.pacing.SubMsTimerMath;
import com.ephemera.core.platform.RawMouseResampler;
import java.util.Locale;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/** Compares equal-speed movement under two clocks or two ways of sampling mouse reports. */
final class MotionStepPreview {
	static final int HEIGHT = 80;
	private static final int SAMPLES = 24;
	private static final long REPORT_NS = 1_000_000L;
	private int fps;
	private boolean showingTimer;
	private String title, direct, smooth, directRange, smoothRange;
	private Steps steps;

	record Steps(double[] direct, double[] smooth, double peak) {}

	static Steps simulateTimer(int fps) {
		if (fps < 20 || fps > 1000) throw new IllegalArgumentException("Unsupported preview rate");
		double[] direct = new double[SAMPLES];
		double[] smooth = new double[SAMPLES];
		double peak = 0;
		long previous = 0;
		for (int i = 0; i < SAMPLES; i++) {
			long now = Math.round((i + 1) * 1e9 / fps);
			long ms = now / 1_000_000L;
			long priorMs = previous / 1_000_000L;
			direct[i] = ms - priorMs;
			smooth[i] = SubMsTimerMath.resolveElapsedMs(ms, priorMs, now, previous, true);
			peak = Math.max(peak, Math.max(direct[i], smooth[i]));
			previous = now;
		}
		return new Steps(direct, smooth, peak);
	}

	/** One count per 1 kHz report, independent of the player's input stream. */
	static Steps simulateMouse(int fps) {
		if (fps < 20 || fps > 1000) throw new IllegalArgumentException("Unsupported preview rate");
		var sampler = new RawMouseResampler();
		double[] direct = new double[SAMPLES];
		double[] smooth = new double[SAMPLES];
		long packet = REPORT_NS;
		double peak = 0;
		// Start in the middle of a steady turn so the onset ramp is off the chart even at 1000 FPS.
		for (int i = -4; i < SAMPLES; i++) {
			long frame = Math.round((i + 5) * 1e9 / fps);
			int count = 0;
			while (packet <= frame) {
				sampler.add(1, 0, 1, packet);
				packet += REPORT_NS;
				count++;
			}
			sampler.sample(frame, frame);
			if (i >= 0) {
				direct[i] = count;
				smooth[i] = sampler.dx();
				peak = Math.max(peak, Math.max(count, sampler.dx()));
			}
		}
		return new Steps(direct, smooth, peak);
	}

	private static String range(double[] values, boolean timer) {
		double min = values[0], max = min;
		for (double step : values) {
			min = Math.min(min, step);
			max = Math.max(max, step);
		}
		String amount = max - min < 0.001 ? String.format(Locale.ROOT, "%.2f", min)
			: Math.round(min) + "–" + Math.round(max);
		return timer ? amount + " ms" : Component.translatable("ephemera.mouse.counts", amount).getString();
	}

	void draw(GuiGraphicsExtractor g, Font font, int x, int y, int w, int rate, boolean enabled, boolean timer) {
		if (fps != rate || showingTimer != timer) {
			fps = rate;
			showingTimer = timer;
			steps = timer ? simulateTimer(rate) : simulateMouse(rate);
			String prefix = timer ? "ephemera.timer." : "ephemera.mouse.";
			title = Component.translatable(prefix + "example", rate).getString();
			direct = Component.translatable(prefix + "direct").getString();
			smooth = Component.translatable(prefix + "smooth").getString();
			directRange = range(steps.direct(), timer);
			smoothRange = range(steps.smooth(), timer);
		}
		UiTheme.box(g, x, y, w, HEIGHT, colors.sunken);
		g.text(font, UiTheme.fit(font, title, w - 18), x + 9, y + 6, colors.secondary, false);
		drawSteps(g, font, x + 9, y + 20, w - 18, direct, directRange, steps.direct(), !enabled);
		drawSteps(g, font, x + 9, y + 48, w - 18, smooth, smoothRange, steps.smooth(), enabled);
	}

	private void drawSteps(GuiGraphicsExtractor g, Font font, int x, int y, int w, String label,
			String range, double[] values, boolean selected) {
		int color = selected ? colors.marker : colors.muted;
		int rangeWidth = font.width(range);
		g.text(font, UiTheme.fit(font, label, w - rangeWidth - 4), x, y, color, false);
		g.text(font, range, x + w - rangeWidth, y, color, false);
		for (int i = 0; i < SAMPLES; i++) {
			int left = x + i * w / SAMPLES;
			int right = x + (i + 1) * w / SAMPLES;
			int height = (int) Math.round(13 * values[i] / steps.peak());
			if (height > 0) g.fill(left, y + 23 - height, right - 1, y + 23, color);
		}
	}
}
