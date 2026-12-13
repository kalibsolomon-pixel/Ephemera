package com.ephemera.core.pacing;

/**
 * A VSync-off FIFO Latest Ready swapchain may run freely or block on image
 * acquisition. Only overlap presentation after sustained free-running frames.
 * Render thread only. The caller consumes the previous image before switching.
 */
public final class LatestReadyOverlap {
	private static final int FAST_INTERVALS = 12;
	private long previousNs;
	private int refreshHz;
	private int fast;

	public void reset() {
		previousNs = 0;
		refreshHz = fast = 0;
	}

	/** A zero rate opts out immediately, including cap changes without a new surface. */
	public boolean onPresent(long nowNs, int eligibleRefreshHz) {
		long elapsed = nowNs - previousNs;
		if (eligibleRefreshHz <= 0 || refreshHz != eligibleRefreshHz || elapsed <= 0) {
			fast = 0;
			refreshHz = eligibleRefreshHz;
			previousNs = nowNs;
			return false;
		}
		previousNs = nowNs;
		long period = 1_000_000_000L / refreshHz;
		// Require twice refresh to enter. A return to near-refresh timing
		// puts acquisition back before input on subsequent frames.
		if (fast == FAST_INTERVALS) {
			if (elapsed < period * 3 / 4) return true;
			fast = 0;
		} else if (elapsed < period / 2) {
			fast++;
		} else {
			fast = 0;
		}
		return fast == FAST_INTERVALS;
	}
}
