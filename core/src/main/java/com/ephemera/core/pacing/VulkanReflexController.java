package com.ephemera.core.pacing;

/**
 * Closed-loop Just-In-Time (Reflex-style) pre-input GPU queue limiter for Vulkan.
 *
 * <p>When uncapped CPU frame time is shorter than GPU frame time, an unthrottled 2-frames-in-flight
 * pipeline accumulates ~2.0 frames of GPU queue latency and stalls after input polling inside
 * {@code blitFromTexture} / {@code submit}. By moving a tiny adaptive delay <em>before</em> input
 * polling and camera updates—just enough for the previous frame's GPU work to retire right as the
 * next frame arrives at {@code submit()}—the pipeline maintains near-full throughput while holding
 * GPU queue depth near ~1.0 frame and eliminating post-input stalls.
 *
 * <p>When the system is CPU-bound or frame-capped, the previous GPU frame is already complete at
 * submit time and the pre-input delay automatically decays to zero.
 */
public final class VulkanReflexController {
	private static final long MIN_FRAME_INTERVAL_NS = 250_000L;
	private static final long MAX_FRAME_INTERVAL_NS = 16_000_000L;
	private static final long PAUSE_GAP_NS = 50_000_000L;
	private static final long MAX_DELAY_NS = 8_000_000L;
	private static final long ATTACK_BASE_NS = 25_000L;
	private static final long ATTACK_MAX_NS = 250_000L;
	private static final long RELEASE_STEP_NS = 8_000L;
	private static final long IDLE_DECAY_NS = 12_000L;
	private static final long HARVEST_WARN_NS = 30_000L;
	private static final long HARVEST_STEP_CAP_NS = 150_000L;

	private long lastSubmitNs;
	private long emaFrameIntervalNs = 1_000_000L;
	private long preInputDelayNs;
	private int consecutiveQueueHits;
	private boolean initialized;

	public void reset() {
		lastSubmitNs = 0L;
		emaFrameIntervalNs = 1_000_000L;
		preInputDelayNs = 0L;
		consecutiveQueueHits = 0;
		initialized = false;
	}

	/**
	 * Computes how long (in nanoseconds) to wait <em>before</em> sampling fresh input on the next
	 * frame. Returns {@code 0} immediately when the previous GPU submission has already retired
	 * (CPU-bound, VSync, or frame-capped).
	 */
	public long computePreInputWaitNs(long nowNs, boolean prevGpuFrameDone) {
		if (!initialized) {
			return 0L;
		}
		if (prevGpuFrameDone) {
			// GPU already retired the previous frame: never add delay and gently release any stored offset.
			if (preInputDelayNs > 0L) {
				preInputDelayNs = Math.max(0L, preInputDelayNs - IDLE_DECAY_NS);
			}
			return 0L;
		}
		long delay = preInputDelayNs;
		if (delay <= 0L) {
			return 0L;
		}
		long elapsed = nowNs - lastSubmitNs;
		if (elapsed < 0L) {
			return 0L;
		}
		long cap = effectiveDelayCapNs();
		long clampedDelay = Math.min(delay, cap);
		long remaining = clampedDelay - elapsed;
		return remaining > 0L ? remaining : 0L;
	}

	/**
	 * Updates the closed-loop controller right before submitting the current frame to Vulkan.
	 *
	 * @param nowNs                  monotonic timestamp at submit
	 * @param prevGpuFrameDone       whether the previous frame's timeline semaphore has already signaled
	 * @param postInputHarvestWaitNs time spent blocking inside {@code blitFromTexture} waiting on async present/acquire
	 */
	public void observeAtSubmit(long nowNs, boolean prevGpuFrameDone, long postInputHarvestWaitNs) {
		if (initialized) {
			long interval = nowNs - lastSubmitNs;
			if (interval >= 50_000L && interval <= PAUSE_GAP_NS) {
				long nextEma = (emaFrameIntervalNs * 7L + interval) >>> 3;
				emaFrameIntervalNs = Math.max(MIN_FRAME_INTERVAL_NS, Math.min(MAX_FRAME_INTERVAL_NS, nextEma));
			} else if (interval > PAUSE_GAP_NS) {
				// World reload / Alt-Tab / long stall: reset delay so we don't carry stale lag forward.
				preInputDelayNs = 0L;
				consecutiveQueueHits = 0;
			}
		} else {
			initialized = true;
		}
		lastSubmitNs = nowNs;

		boolean harvestStalled = postInputHarvestWaitNs > HARVEST_WARN_NS;
		if (!prevGpuFrameDone || harvestStalled) {
			consecutiveQueueHits++;
			long step = ATTACK_BASE_NS;
			if (!prevGpuFrameDone) {
				long scaled = (preInputDelayNs >>> 2) + ATTACK_BASE_NS;
				step = Math.max(ATTACK_BASE_NS, Math.min(ATTACK_MAX_NS, scaled));
				if (consecutiveQueueHits >= 3) {
					step = Math.min(ATTACK_MAX_NS, step + (ATTACK_BASE_NS >>> 1));
				}
			}
			if (harvestStalled) {
				long harvestBoost = Math.min(HARVEST_STEP_CAP_NS, postInputHarvestWaitNs >>> 1);
				step = Math.max(step, harvestBoost);
			}
			long cap = effectiveDelayCapNs();
			preInputDelayNs = Math.min(cap, preInputDelayNs + step);
		} else {
			consecutiveQueueHits = 0;
			if (preInputDelayNs > 0L) {
				preInputDelayNs = Math.max(0L, preInputDelayNs - RELEASE_STEP_NS);
			}
		}
	}

	private long effectiveDelayCapNs() {
		// Never delay longer than one smoothed frame interval (nor above MAX_DELAY_NS).
		return Math.min(MAX_DELAY_NS, Math.max(500_000L, emaFrameIntervalNs));
	}

	public long preInputDelayNs() {
		return preInputDelayNs;
	}

	public long emaFrameIntervalNs() {
		return emaFrameIntervalNs;
	}

	public int consecutiveQueueHits() {
		return consecutiveQueueHits;
	}
}
