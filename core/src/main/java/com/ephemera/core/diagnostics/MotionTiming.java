package com.ephemera.core.diagnostics;

/** Compares each interpolation step with the frame interval that ended on that frame. */
public final class MotionTiming {
	public record Peak(double frameMs, double motionMs) {
		public double gapMs() { return Math.abs(frameMs - motionMs); }
	}

	private final float[] frames = new float[600];
	private final float[] steps = new float[frames.length];
	private int cursor, count;
	private long previousNs;
	private long previousOffsetNs;
	private boolean continuous;
	private Timeline timeline;

	/** One paired sample per column, ordered from oldest to newest. */
	public static final class Timeline {
		public static final int BINS = 40;
		private final Peak[] pairs = new Peak[BINS];
		private int largest;
		private double scale;

		private Timeline(MotionTiming source) {
			int oldest = source.cursor - source.count + source.frames.length;
			int bins = Math.min(BINS, source.count);
			for (int bin = 0; bin < bins; bin++) {
				int start = bin * source.count / bins;
				int end = (bin + 1) * source.count / bins;
				int best = (oldest + start) % source.frames.length;
				for (int i = start + 1; i < end; i++) {
					int index = (oldest + i) % source.frames.length;
					if (source.gap(index) > source.gap(best)) best = index;
				}
				var pair = new Peak(source.frames[best], source.steps[best]);
				int column = BINS - bins + bin;
				pairs[column] = pair;
				if (bin == 0 || pair.gapMs() > pairs[largest].gapMs()) largest = column;
				scale = Math.max(scale, Math.max(pair.frameMs(), pair.motionMs()));
			}
		}

		public Peak pair(int bin) { return pairs[bin]; }
		public int largest() { return largest; }
		public double scale() { return scale; }
	}

	public Timeline timeline() {
		if (count == 0) return null;
		if (timeline == null) timeline = new Timeline(this);
		return timeline;
	}

	public void reset() {
		count = cursor = 0;
		timeline = null;
		suspend();
	}

	public void suspend() {
		continuous = false;
	}

	public void frame(long nowNs, double motionMs) {
		frame(nowNs, motionMs, 0);
	}

	public void frame(long nowNs, double motionMs, long renderOffsetNs) {
		// A later visual sample on the tick frame uses part of the next clock delta.
		if (continuous) motionMs += (renderOffsetNs - previousOffsetNs) * 1e-6;
		previousOffsetNs = renderOffsetNs;
		if (!Double.isFinite(motionMs) || motionMs < 0 || motionMs * 1e6 > FrameMetrics.MAX_PLAUSIBLE_DT_NS) {
			suspend();
			return;
		}
		long elapsed = nowNs - previousNs;
		if (continuous && elapsed > 0 && elapsed <= FrameMetrics.MAX_PLAUSIBLE_DT_NS) {
			timeline = null;
			frames[cursor] = elapsed / 1_000_000f;
			steps[cursor] = (float) motionMs;
			cursor = (cursor + 1) % frames.length;
			if (count < frames.length) count++;
		}
		previousNs = nowNs;
		continuous = true;
	}

	/** Keep the pair from the same frame, even if neither duration is the longest. */
	public Peak peak() {
		var view = timeline();
		return view == null ? null : view.pair(view.largest());
	}

	private double gap(int i) {
		return Math.abs((double) frames[i] - steps[i]);
	}
}
