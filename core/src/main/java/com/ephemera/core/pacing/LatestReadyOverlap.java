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
	private int slow;

	/** An overlap decision from the last present can outlive window focus or visibility. */
	public static boolean canWaitBeforeInput(boolean active, boolean minimized) {
		return active && !minimized;
	}

	public void reset() {
		previousNs = 0;
		refreshHz = fast = 0;
		slow = 0;
	}

	/** A zero rate opts out immediately, including cap changes without a new surface. */
	public boolean onPresent(long nowNs, int eligibleRefreshHz) {
		return onPresent(nowNs, eligibleRefreshHz, 0L);
	}

	public boolean onPresent(long nowNs, int eligibleRefreshHz, long acquireWaitNs) {
		long elapsed = nowNs - previousNs;
		if (eligibleRefreshHz <= 0 || refreshHz != eligibleRefreshHz || elapsed <= 0) {
			fast = 0;
			slow = 0;
			refreshHz = eligibleRefreshHz;
			previousNs = nowNs;
			return false;
		}
		previousNs = nowNs;
		long period = 1_000_000_000L / refreshHz;
		// Enter only after sustained twice-refresh throughput. A single slow render
		// (e.g. GC) does not justify draining the queue without a real image wait.
		if (acquireWaitNs >= period / 2) {
			fast = slow = 0;
		} else if (fast == FAST_INTERVALS) {
			slow = elapsed >= period * 3 / 4 ? slow + 1 : 0;
			if (slow >= 3) fast = slow = 0;
		} else {
			fast = elapsed < period / 2 ? fast + 1 : 0;
		}
		return fast == FAST_INTERVALS;
	}
}
