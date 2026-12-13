package com.ephemera.core.diagnostics;

import java.util.Arrays;

/**
 * Measures how much input timing shifts relative to frame delivery. A fixed delay is
 * harmless to cadence. A 1 ms early read followed by a normal read can produce short
 * and long turns even if the frame times are identical. No pointer data is stored.
 */
public final class InputCadence {
	private final long[] changes = new long[600];
	private final long[] scratch = new long[changes.length];
	private int count;
	private int cursor;
	private long pendingNs;
	private long lastFrameNs;
	private long lastDelayNs;

	public void reset() {
		count = cursor = 0;
		lastFrameNs = pendingNs = 0L;
	}

	public void sampled(long nowNs) {
		pendingNs = nowNs;
	}

	/** Missing samples (menus, focus changes) break the sequence but keep the last reading. */
	public void frame(long nowNs) {
		long input = pendingNs;
		pendingNs = 0L;
		if (input == 0L || input > nowNs || (lastFrameNs != 0L && input <= lastFrameNs)) {
			lastFrameNs = 0L;
			return;
		}
		long delay = nowNs - input;
		if (lastFrameNs != 0L && nowNs - lastFrameNs <= FrameMetrics.MAX_PLAUSIBLE_DT_NS) {
			changes[cursor] = Math.abs(delay - lastDelayNs);
			cursor = (cursor + 1) % changes.length;
			if (count < changes.length) count++;
		}
		lastDelayNs = delay;
		lastFrameNs = nowNs;
	}

	/** Wait for a full percentile's worth of samples before reporting a value. */
	public double p99Ms() {
		if (count < 100) return Double.NaN;
		System.arraycopy(changes, 0, scratch, 0, count);
		Arrays.sort(scratch, 0, count);
		return scratch[(int) Math.ceil(count * 0.99) - 1] / 1e6;
	}
}
