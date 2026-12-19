package com.ephemera.core.diagnostics;

import java.util.Arrays;

/**
 * Zero-allocation ring buffer for accurate frame-time distribution statistics:
 * average FPS, mean/median/p95/p99 frame times, and 1% / 0.1% low FPS.
 */
public final class FrameMetrics {
	/** Gaps longer than this (system sleep, settings re-opened after minutes idle) are never sampled. */
	static final long MAX_PLAUSIBLE_DT_NS = 5_000_000_000L;

	private final long[] frameNanos;
	private final long[] scratch;
	private final long windowNs;
	private long durationNs;
	private int cursor;
	private int count;
	private long lastFrameNs;

	public FrameMetrics(int capacity) {
		this(capacity, Long.MAX_VALUE);
	}

	/** Count active gameplay time only. Capacity also bounds memory on uncapped clients. */
	public FrameMetrics(int capacity, long windowNs) {
		if (capacity < 1 || windowNs <= 0) throw new IllegalArgumentException();
		this.windowNs = windowNs;
		this.frameNanos = new long[capacity];
		this.scratch = new long[capacity];
	}

	public void reset() {
		durationNs = 0;
		cursor = 0;
		count = 0;
		lastFrameNs = 0L;
	}

	/** Rebase the next timestamp without discarding the last gameplay distribution. */
	public void suspend() {
		lastFrameNs = 0;
	}

	public void recordTimestamp(long nowNs) {
		if (lastFrameNs != 0L) {
			long dt = nowNs - lastFrameNs;
			// An implausible gap is a pause in sampling, not a frame time: rebase the origin so it
			// never poisons the rolling window with a multi-second spike.
			if (dt > 0L && dt <= MAX_PLAUSIBLE_DT_NS) {
				if (count == frameNanos.length) {
					durationNs -= frameNanos[cursor];
					count--;
				}
				frameNanos[cursor] = dt;
				cursor = (cursor + 1) % frameNanos.length;
				durationNs += dt;
				count++;
				while (count > 1 && durationNs > windowNs) {
					durationNs -= frameNanos[(cursor + frameNanos.length - count) % frameNanos.length];
					count--;
				}
			}
		}
		lastFrameNs = nowNs;
	}

	/**
	 * Copies the most recent {@code min(sampleCount, dst.length, maxCount)} frame durations (in
	 * milliseconds) into {@code dst}, ordered oldest to newest, and returns how many were copied.
	 * Zero-allocation: reads straight off the ring buffer.
	 */
	public int copyRecentMs(float[] dst, int maxCount) {
		if (dst == null || maxCount <= 0 || count == 0) {
			return 0;
		}
		int cap = frameNanos.length;
		int n = Math.min(count, Math.min(dst.length, maxCount));
		int start = (cursor - n + cap) % cap;
		for (int i = 0; i < n; i++) {
			dst[i] = frameNanos[(start + i) % cap] / 1_000_000.0f;
		}
		return n;
	}

	/** Reduce consecutive groups of frames to their slowest sample without dropping a partial group. */
	public static int copyPeaks(float[] frames, int count, float[] points, int width) {
		int n = Math.min(count, frames.length);
		int columns = Math.min(Math.min(n, width), points.length);
		if (columns <= 0) return 0;
		int from = 0;
		for (int i = 0; i < columns; i++) {
			int end = (int) ((long) (i + 1) * n / columns);
			float peak = frames[from++];
			while (from < end) peak = Math.max(peak, frames[from++]);
			points[i] = peak;
		}
		return columns;
	}

	public Snapshot snapshot() {
		return snapshot(frameNanos.length);
	}

	/** Limit sorting cost for the live HUD. The paused settings screen can use the full window. */
	public Snapshot snapshot(int maxFrames) {
		int n = Math.min(count, maxFrames);
		if (n <= 0) return Snapshot.EMPTY;
		int first = (cursor + frameNanos.length - n) % frameNanos.length;
		int contiguous = Math.min(n, frameNanos.length - first);
		System.arraycopy(frameNanos, first, scratch, 0, contiguous);
		if (n > contiguous) System.arraycopy(frameNanos, 0, scratch, contiguous, n - contiguous);
		Arrays.sort(scratch, 0, n);

		long totalNs = 0L;
		for (int i = 0; i < n; i++) {
			totalNs += scratch[i];
		}

		double meanMs = (totalNs / (double) n) / 1_000_000.0;
		double avgFps = totalNs > 0L ? (n * 1_000_000_000.0) / totalNs : 0.0;
		double medianMs = percentile(scratch, n, 0.50) / 1_000_000.0;
		double p95Ms = percentile(scratch, n, 0.95) / 1_000_000.0;
		double p99Ms = percentile(scratch, n, 0.99) / 1_000_000.0;
		double p999Ms = percentile(scratch, n, 0.999) / 1_000_000.0;

		double onePercentLowFps = tailMeanFps(scratch, n, 0.01);
		double pointOnePercentLowFps = tailMeanFps(scratch, n, 0.001);

		return new Snapshot(
			n,
			avgFps,
			meanMs,
			medianMs,
			p95Ms,
			p99Ms,
			p999Ms,
			onePercentLowFps,
			pointOnePercentLowFps
		);
	}

	private static long percentile(long[] sorted, int n, double p) {
		int idx = Math.min(n - 1, Math.max(0, (int) Math.ceil(p * n) - 1));
		return sorted[idx];
	}

	private static double tailMeanFps(long[] sorted, int n, double tailFraction) {
		int tailCount = Math.max(1, (int) Math.ceil(n * tailFraction));
		long sumNs = 0L;
		for (int i = n - tailCount; i < n; i++) {
			sumNs += sorted[i];
		}
		return sumNs > 0L ? (tailCount * 1_000_000_000.0) / sumNs : 0.0;
	}

	public record Snapshot(
		int samples,
		double avgFps,
		double meanMs,
		double medianMs,
		double p95Ms,
		double p99Ms,
		double p999Ms,
		double onePercentLowFps,
		double pointOnePercentLowFps
	) {
		/** With fewer samples the 0.1% tail is just a single worst frame. */
		public boolean hasPointOnePercentLow() {
			return samples > 1000;
		}

		public static final Snapshot EMPTY = new Snapshot(0, 0, 0, 0, 0, 0, 0, 0, 0);
	}
}
