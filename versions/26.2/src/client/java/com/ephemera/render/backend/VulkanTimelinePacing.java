package com.ephemera.render.backend;

/**
 * Render-thread estimate of the interval between two completed GPU submissions.
 * Only a measured wait on the older frame can fund a later input sample.
 */
public final class VulkanTimelinePacing {
	/** Pre-input retirement budget: absorbs multi-ms GPU stalls before mouse sampling without splitting across input. */
	public static final long PRE_INPUT_WAIT_BUDGET_NS = 25_000_000L;
	/** Waits longer than this are abnormal stalls and must not feed the completion cadence estimator. */
	private static final long MAX_ESTIMATOR_WAIT_NS = 2_500_000L;
	private static final long WARMUP_NS = 15_000_000_000L;
	private static final long STALE_NS = 4_000_000L;
	private static final int WARMUP_FRAMES = 128;
	private static final long LARGE_EXIT_NS = 1_360_000L;

	private boolean started;
	private long firstGameplayNs;
	private int warmupFrames;
	private long windowStartNs;
	private boolean ready;
	private long lastCompletionNs;
	private long periodNs;

	private long lastFrameNs;
	private long meanFrameNs;
	private boolean spareSlot;

	VulkanTimelinePacing() {}

	// Keep native Reflex through slow startup frames. Hand off early only after a
	// full window at the faster cadence. Pauses and mode changes never restart it.
	boolean warmedUp(long nowNs) {
		if (ready) return true;
		if (!started) {
			started = true;
			firstGameplayNs = windowStartNs = nowNs;
			return false;
		}
		if (nowNs - firstGameplayNs >= WARMUP_NS) {
			ready = true;
		} else if (++warmupFrames == WARMUP_FRAMES) {
			long elapsed = nowNs - windowStartNs;
			ready = elapsed > 0L && elapsed < WARMUP_FRAMES * LARGE_EXIT_NS;
			windowStartNs = nowNs;
			warmupFrames = 0;
		}
		return ready;
	}

	// Use the already allocated fourth slot only at a sustained high frame rate.
	// Hysteresis avoids draining the queue every time a single frame crosses the threshold.
	void observeFrame(long nowNs, boolean largeSurface) {
		long elapsed = nowNs - lastFrameNs;
		if (lastFrameNs == 0L || elapsed <= 0L || elapsed >= STALE_NS) {
			spareSlot = false;
			meanFrameNs = largeSurface ? 1_500_000L : 1_000_000L;
		} else {
			meanFrameNs = (meanFrameNs * 15L + elapsed) >>> 4;
			spareSlot = largeSurface ? meanFrameNs < (spareSlot ? LARGE_EXIT_NS : 1_270_000L)
				: meanFrameNs < (spareSlot ? 920_000L : 800_000L);
		}
		lastFrameNs = nowNs;
	}

	// Under very short intervals, polling competes with tick and chunk workers.
	boolean pollFastSlot() {
		return spareSlot && meanFrameNs >= 420_000L;
	}

	boolean useSpareSlot() {
		return spareSlot;
	}

	void reset() {
		lastFrameNs = 0L;
		spareSlot = false;
		lastCompletionNs = 0L;
		periodNs = 0L;
	}

	public void invalidateCompletion() {
		lastCompletionNs = 0L;
		periodNs = 0L;
	}

	public boolean shouldPoll(long nowNs) {
		return periodNs > 1_000_000L && periodNs < 2_000_000L
			&& nowNs - lastCompletionNs < STALE_NS;
	}

	/** Shorten the input delay on late completions and absorb part of an early completion. */
	public long observeCompletion(long startNs, long doneNs) {
		long waited = doneNs - startNs;
		if (waited < 0L || waited > MAX_ESTIMATOR_WAIT_NS) {
			invalidateCompletion();
			return 0L;
		}
		long interval = doneNs - lastCompletionNs;
		boolean first = lastCompletionNs == 0L;
		lastCompletionNs = doneNs;
		if (first || interval <= 0L || interval >= STALE_NS) {
			periodNs = 0L;
			return 0L;
		}
		periodNs = (periodNs * 7L + interval) >>> 3;
		if (periodNs <= 1_000_000L || waited <= 120_000L) return 0L;
		// A spare slot gives the CPU more headroom. Correct only half the timing error
		// so an early/late pair cannot move the full jitter into the next input sample.
		long bias = (periodNs - interval) / 2L;
		long target = Math.max(0L, periodNs - (spareSlot ? 560_000L : 890_000L) + bias);
		return Math.min(waited, Math.min(700_000L, target));
	}
}
