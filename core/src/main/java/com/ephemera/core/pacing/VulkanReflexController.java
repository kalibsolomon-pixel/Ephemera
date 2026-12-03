package com.ephemera.core.pacing;

/**
 * Hardware-timestamp Just-In-Time (Reflex-style) pre-input GPU queue limiter for Vulkan.
 *
 * <p>Uses exact non-blocking Vulkan GPU frame timestamps ({@code gpuBusyNs}) paired with measured
 * render-thread CPU work ({@code cpuWorkNs}) to place just enough pre-input delay before
 * {@code pollEvents()} so each frame arrives at {@code submit()} shortly before the previous GPU
 * frame completes:
 * <pre>
 *   targetDelay = max(0, emaGpuBusyNs - emaCpuWorkNs - headroomNs)
 * </pre>
 * Keeping {@code headroomNs} positive guarantees the GPU never sits idle (preserving ~100% of
 * uncapped FPS) while eliminating the extra queued frame in front of the GPU.
 *
 * <p>When hardware GPU timestamps are unavailable, falls back to a strictly bounded symmetric
 * controller (capped at 250 us) that can never ratchet into CPU+GPU serialization.
 */
public final class VulkanReflexController {
	private static final long MIN_SAMPLE_NS = 50_000L;
	private static final long MAX_CPU_SAMPLE_NS = 16_000_000L;
	private static final long MAX_GPU_SAMPLE_NS = 32_000_000L;
	private static final long PAUSE_GAP_NS = 50_000_000L;
	private static final long MAX_DELAY_NS = 8_000_000L;

	// Headroom margin so the CPU always feeds the GPU slightly before the previous frame retires (0% GPU idle bubble).
	private static final long MIN_HEADROOM_NS = 70_000L;
	private static final long MAX_HEADROOM_NS = 220_000L;

	// Conservative symmetric fallback when GPU timestamp queries are unsupported.
	private static final long FALLBACK_STEP_NS = 12_000L;
	private static final long FALLBACK_MAX_DELAY_NS = 250_000L;

	private long lastSubmitNs;
	private long emaCpuWorkNs = 500_000L;
	private long emaGpuBusyNs;
	private long preInputDelayNs;
	private boolean initialized;
	private boolean hasGpuTiming;

	public void reset() {
		lastSubmitNs = 0L;
		emaCpuWorkNs = 500_000L;
		emaGpuBusyNs = 0L;
		preInputDelayNs = 0L;
		initialized = false;
		hasGpuTiming = false;
	}

	/**
	 * Records a freshly read non-blocking hardware Vulkan GPU frame duration (nanoseconds).
	 */
	public void observeGpuDuration(long gpuBusyNs) {
		if (gpuBusyNs < MIN_SAMPLE_NS || gpuBusyNs > MAX_GPU_SAMPLE_NS) {
			return;
		}
		if (!hasGpuTiming) {
			emaGpuBusyNs = gpuBusyNs;
			hasGpuTiming = true;
		} else {
			// Clamp extreme single-frame outliers (e.g. shader/pipeline hitch) to 2x current EMA.
			long clamped = Math.min(gpuBusyNs, Math.max(2_000_000L, emaGpuBusyNs << 1));
			emaGpuBusyNs = (emaGpuBusyNs * 7L + clamped) >>> 3;
		}
	}

	public boolean hasGpuTiming() {
		return hasGpuTiming;
	}

	/**
	 * Computes how long (in nanoseconds) to wait <em>before</em> sampling fresh input on the next
	 * frame. Returns {@code 0} immediately when the previous GPU submission has already retired
	 * (CPU-bound, VSync, or frame-capped) or when target delay is zero.
	 */
	public long computePreInputWaitNs(long nowNs, boolean prevGpuFrameDone) {
		if (!initialized || preInputDelayNs <= 0L) {
			return 0L;
		}
		if (prevGpuFrameDone) {
			if (!hasGpuTiming) {
				preInputDelayNs = Math.max(0L, preInputDelayNs - FALLBACK_STEP_NS);
			}
			return 0L;
		}
		long elapsed = nowNs - lastSubmitNs;
		if (elapsed < 0L) {
			return 0L;
		}
		long remaining = preInputDelayNs - elapsed;
		return remaining > 0L ? remaining : 0L;
	}

	/**
	 * Updates the controller right before submitting the current frame to Vulkan.
	 *
	 * @param nowNs            monotonic timestamp at submit
	 * @param cpuWorkNs        pure CPU work duration from input poll to submit (nanoseconds), or &lt;= 0 if unknown
	 * @param prevGpuFrameDone whether the previous frame's timeline semaphore has already signaled (used only in fallback mode)
	 */
	public void observeAtSubmit(long nowNs, long cpuWorkNs, boolean prevGpuFrameDone) {
		if (initialized) {
			long interval = nowNs - lastSubmitNs;
			if (interval > PAUSE_GAP_NS || interval < 0L) {
				preInputDelayNs = 0L;
				lastSubmitNs = nowNs;
				return;
			}
		} else {
			initialized = true;
		}
		lastSubmitNs = nowNs;

		if (cpuWorkNs >= MIN_SAMPLE_NS && cpuWorkNs <= MAX_CPU_SAMPLE_NS) {
			// Clamp 20 Hz tick spike outliers so steady-state CPU baseline tracks typical non-tick frames.
			long clampedCpu = Math.min(cpuWorkNs, Math.max(1_000_000L, emaCpuWorkNs << 1));
			emaCpuWorkNs = (emaCpuWorkNs * 7L + clampedCpu) >>> 3;
		}

		if (hasGpuTiming) {
			long headroomNs = Math.max(MIN_HEADROOM_NS, Math.min(MAX_HEADROOM_NS, (emaGpuBusyNs * 14L) / 100L));
			long targetDelayNs = emaGpuBusyNs - emaCpuWorkNs - headroomNs;
			if (targetDelayNs <= 0L) {
				preInputDelayNs = (preInputDelayNs * 3L) >>> 2;
				if (preInputDelayNs < 10_000L) {
					preInputDelayNs = 0L;
				}
			} else {
				// Never delay more than 75% of GPU time (impossible to serialize CPU + GPU).
				long maxSafe = Math.min(MAX_DELAY_NS, (emaGpuBusyNs * 3L) >>> 2);
				long clampedTarget = Math.min(targetDelayNs, maxSafe);
				preInputDelayNs = (preInputDelayNs * 3L + clampedTarget) >>> 2;
			}
			return;
		}

		// Fallback without GPU timestamps: symmetric bounded step, capped well below CPU serialization.
		long fallbackCap = Math.min(FALLBACK_MAX_DELAY_NS, Math.max(50_000L, emaCpuWorkNs >>> 1));
		if (!prevGpuFrameDone) {
			preInputDelayNs = Math.min(fallbackCap, preInputDelayNs + FALLBACK_STEP_NS);
		} else if (preInputDelayNs > 0L) {
			preInputDelayNs = Math.max(0L, preInputDelayNs - FALLBACK_STEP_NS);
		}
	}

	public long preInputDelayNs() {
		return preInputDelayNs;
	}

	public long emaCpuWorkNs() {
		return emaCpuWorkNs;
	}

	public long emaGpuBusyNs() {
		return emaGpuBusyNs;
	}
}
