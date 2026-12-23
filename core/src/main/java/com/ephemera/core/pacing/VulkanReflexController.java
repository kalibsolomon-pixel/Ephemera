package com.ephemera.core.pacing;

/**
 * Hardware-timestamp, GPU-start-anchored Reflex controller for Vulkan.
 *
 * <p>Measures full-frame GPU execution ({@code gpuBusy = BOTTOM(S) - TOP(S)}, including swapchain
 * blit) and direct hardware GPU idle gaps ({@code gpuIdle = max(0, TOP(S) - BOTTOM(S-1))}) in the
 * same GPU clock domain (no clock calibration required). Combines them with measured end-of-wait
 * to {@code vkQueueSubmit2KHR}-arrival lead time (tracked separately for 20 Hz game-tick vs
 * non-tick frames) to anchor each frame directly onto the GPU's predicted completion:
 * <pre>
 *   anchor = max(arriveNs(S), awaitBlockReturnNs(S-1))
 *   wait   = clamp(anchor + emaGpuBusyNs - cpuLeadPred[tick?] - marginNs - nowNs, 0, emaGpuBusyNs)
 * </pre>
 *
 * <p>The {@code marginNs} guard band is closed-loop regulated directly by hardware {@code gpuIdle}
 * (fast attack if any GPU idle gap &gt; 15 us appears, gentle release when queue stays full), plus
 * a 64-frame safety governor that suspends waits if &gt;10% of frames see GPU idle bubbles. This
 * maintains near-100% uncapped GPU throughput while holding queue depth near ~1.05 frames with
 * steady input-to-display latency.
 */
public final class VulkanReflexController {
	private static final long MIN_SAMPLE_NS = 30_000L;
	private static final long MAX_CPU_LEAD_NS = 16_000_000L;
	private static final long MAX_GPU_BUSY_NS = 32_000_000L;
	private static final long PAUSE_GAP_NS = 50_000_000L;

	private static final long IDLE_THRESHOLD_NS = 15_000L;
	private static final long MIN_MARGIN_NS = 20_000L;
	private static final long INITIAL_MARGIN_NS = 50_000L;
	private static final long MAX_MARGIN_NS = 300_000L;
	private static final long MARGIN_ATTACK_CAP_NS = 100_000L;
	private static final long MARGIN_RELEASE_STEP_NS = 2_000L;
	private static final int MARGIN_RELEASE_STREAK = 4;

	private static final int GOVERNOR_MIN_SAMPLES = 32;
	private static final int GOVERNOR_MAX_IDLE_HITS = 6; // > 6/64 (~10%) triggers cooldown
	private static final long GOVERNOR_COOLDOWN_NS = 1_000_000_000L;

	// Asymmetric fallback used only when a driver lacks Vulkan timestamp query support.
	private static final long FALLBACK_UP_NS = 25_000L;
	private static final long FALLBACK_DOWN_NS = 4_000L;
	private static final long FALLBACK_MAX_DELAY_NS = 400_000L;

	private long lastArriveNs;
	private long lastAwaitBlockReturnNs;
	private long predictedGpuEndNs;
	private long lastObservedSubmitId;
	private boolean lastObservedEstimated;
	private boolean lastSubmitComplete;
	private long preStepArriveNs;
	private long preStepAwaitBlockReturnNs;
	private long preStepPredictedGpuEndNs;
	private long preStepFallbackDelayNs;
	private long emaGpuBusyNs;
	private long emaCpuLeadNonTickNs = 500_000L;
	private long emaCpuLeadTickNs = 900_000L;
	private boolean hasCpuLeadNonTick;
	private boolean lastNonTickOverGpuBudget;
	private boolean hasCpuLeadTick;
	private boolean hasGpuTiming;

	private long marginNs = INITIAL_MARGIN_NS;
	private int noIdleStreak;
	private long idleWindowMask;
	private int idleWindowSamples;
	private long governorSuspendUntilNs;

	private long fallbackDelayNs;

	/**
	 * With GPU timing, predict from the earliest possible arrival until the worker reports
	 * the real one. Adding speculative latency here also delays the next input poll and
	 * can leave a fast GPU idle. Keep the legacy delay for the timer-free fallback.
	 */
	public long provisionalArrivalNs(long enqueueNs) {
		return hasGpuTiming ? enqueueNs : enqueueNs + 80_000L;
	}

	public void reset() {
		lastArriveNs = 0L;
		lastAwaitBlockReturnNs = 0L;
		predictedGpuEndNs = 0L;
		lastObservedSubmitId = 0L;
		lastObservedEstimated = false;
		lastSubmitComplete = false;
		preStepArriveNs = 0L;
		preStepAwaitBlockReturnNs = 0L;
		preStepPredictedGpuEndNs = 0L;
		preStepFallbackDelayNs = 0L;
		emaGpuBusyNs = 0L;
		emaCpuLeadNonTickNs = 500_000L;
		emaCpuLeadTickNs = 900_000L;
		hasCpuLeadNonTick = false;
		lastNonTickOverGpuBudget = false;
		hasCpuLeadTick = false;
		hasGpuTiming = false;
		marginNs = INITIAL_MARGIN_NS;
		noIdleStreak = 0;
		idleWindowMask = 0L;
		idleWindowSamples = 0;
		governorSuspendUntilNs = 0L;
		fallbackDelayNs = 0L;
	}

	/**
	 * Records hardware Vulkan GPU timestamps for a retired frame: full-frame execution duration
	 * (including swapchain blit) and the direct hardware idle gap since the previous frame ended.
	 *
	 * @param reflexWaited whether Reflex actually inserted a pre-input wait on this retired frame
	 *                     (idle gaps on frames with zero Reflex wait are CPU-bound, not Reflex-caused)
	 */
	public void observeHardwareGpuSample(long gpuBusyNs, long gpuIdleNs, boolean reflexWaited, long nowNs) {
		if (gpuBusyNs < MIN_SAMPLE_NS || gpuBusyNs > MAX_GPU_BUSY_NS) {
			return;
		}
		if (!hasGpuTiming) {
			emaGpuBusyNs = gpuBusyNs;
			hasGpuTiming = true;
		} else {
			long clamped = Math.min(gpuBusyNs, Math.max(2_000_000L, emaGpuBusyNs << 1));
			emaGpuBusyNs = (emaGpuBusyNs * 7L + clamped) >>> 3;
		}

		// Ignore massive idle gaps from Alt-Tab / world load / frame caps (> 4x GPU frame time).
		long maxTrackableIdle = Math.max(2_000_000L, emaGpuBusyNs << 2);
		if (gpuIdleNs < 0L || gpuIdleNs > maxTrackableIdle) {
			return;
		}

		boolean idleHit = gpuIdleNs > IDLE_THRESHOLD_NS;
		// Only blame margin & the safety governor for idle bubbles on frames where Reflex actually waited.
		boolean reflexCausedIdle = idleHit && reflexWaited;
		idleWindowMask = (idleWindowMask << 1) | (reflexCausedIdle ? 1L : 0L);
		if (idleWindowSamples < 64) {
			idleWindowSamples++;
		}

		if (reflexCausedIdle) {
			noIdleStreak = 0;
			long boost = Math.min(gpuIdleNs, MARGIN_ATTACK_CAP_NS);
			marginNs = Math.min(MAX_MARGIN_NS, marginNs + boost);
		} else if (!idleHit) {
			noIdleStreak++;
			if (noIdleStreak >= MARGIN_RELEASE_STREAK && marginNs > MIN_MARGIN_NS) {
				marginNs = Math.max(MIN_MARGIN_NS, marginNs - MARGIN_RELEASE_STEP_NS);
			}
		} else {
			// CPU-bound idle gap (reflexWaited == false): keep margin ready near baseline, don't ratchet up.
			noIdleStreak = 0;
			if (marginNs > INITIAL_MARGIN_NS) {
				marginNs = Math.max(INITIAL_MARGIN_NS, marginNs - MARGIN_RELEASE_STEP_NS);
			}
		}

		if (idleWindowSamples >= GOVERNOR_MIN_SAMPLES
			&& Long.bitCount(idleWindowMask) > GOVERNOR_MAX_IDLE_HITS) {
			governorSuspendUntilNs = nowNs + GOVERNOR_COOLDOWN_NS;
			idleWindowMask = 0L;
			idleWindowSamples = 0;
			noIdleStreak = 0;
			marginNs = Math.min(MAX_MARGIN_NS, marginNs + 50_000L);
		}
	}

	/**
	 * Records the measured (or conservatively estimated) CPU-side submission arrival of a frame.
	 *
	 * <p>When the async submit worker has not yet finished {@code vkQueueSubmit2KHR} for
	 * {@code submitIndex}, the caller may first pass an estimate ({@code estimated = true}) and
	 * later pass the exact measured timestamp ({@code estimated = false}) for the same
	 * {@code submitIndex}. The real observation replaces the estimate from the saved pre-step
	 * state so the FIFO GPU completion predictor is never double-advanced or falsely reset.
	 *
	 * @param submitIndex        monotonic timeline submit id for this frame
	 * @param arriveNs           monotonic timestamp when {@code vkQueueSubmit2KHR} finished (or conservative estimate)
	 * @param estimated          whether {@code arriveNs} is a provisional estimate awaiting the worker timestamp
	 * @param waitEndNs          monotonic timestamp when this frame exited its pre-input wait (before {@code pollEvents})
	 * @param frameHadGameTick   whether a 20 Hz {@code Minecraft.tick()} ran during this frame
	 * @param awaitBlockReturnNs timestamp when {@code awaitSubmitCompletion(S-1)} actually blocked &amp; returned, or 0 if it did not block
	 * @param prevDoneAtSubmit   whether the previous submit had already signaled at submit time (fallback mode only)
	 */
	public void observeSubmitArrival(
		long submitIndex,
		long arriveNs,
		boolean estimated,
		long waitEndNs,
		boolean frameHadGameTick,
		long awaitBlockReturnNs,
		boolean prevDoneAtSubmit
	) {
		if (submitIndex <= 0L || arriveNs <= 0L) {
			return;
		}
		if (submitIndex < lastObservedSubmitId) {
			return;
		}
		if (submitIndex == lastObservedSubmitId) {
			if (!lastObservedEstimated || estimated) {
				return;
			}
			// Replace provisional estimate for this submitIndex with its measured arrival from saved pre-step state.
			lastArriveNs = preStepArriveNs;
			lastAwaitBlockReturnNs = preStepAwaitBlockReturnNs;
			predictedGpuEndNs = preStepPredictedGpuEndNs;
			fallbackDelayNs = preStepFallbackDelayNs;
		} else {
			preStepArriveNs = lastArriveNs;
			preStepAwaitBlockReturnNs = lastAwaitBlockReturnNs;
			preStepPredictedGpuEndNs = predictedGpuEndNs;
			preStepFallbackDelayNs = fallbackDelayNs;
			lastObservedSubmitId = submitIndex;
			lastSubmitComplete = false;
		}
		lastObservedEstimated = estimated;

		if (lastArriveNs > 0L) {
			long gap = arriveNs - lastArriveNs;
			if (gap > PAUSE_GAP_NS || gap < 0L) {
				lastArriveNs = arriveNs;
				lastAwaitBlockReturnNs = 0L;
				predictedGpuEndNs = hasGpuTiming && !lastSubmitComplete ? arriveNs + emaGpuBusyNs : 0L;
				fallbackDelayNs = 0L;
				// GPU retirement can update this streak between the provisional and
				// measured arrivals. Only a confirmed discontinuity can reset it here.
				if (!estimated) {
					noIdleStreak = 0;
					lastNonTickOverGpuBudget = false;
				}
				return;
			}
		}
		lastArriveNs = arriveNs;
		lastAwaitBlockReturnNs = awaitBlockReturnNs;
		if (hasGpuTiming && !lastSubmitComplete) {
			long floorStart = Math.max(arriveNs, awaitBlockReturnNs);
			// FIFO GPU queue prediction: Frame S starts once both submitted AND previous GPU work retires.
			// Clamp predicted start to at most 1 queued frame ahead of arriveNs so small EMA errors never drift.
			long maxQueuedStart = arriveNs + emaGpuBusyNs;
			long gpuStartPredNs = Math.max(floorStart, Math.min(predictedGpuEndNs, maxQueuedStart));
			predictedGpuEndNs = gpuStartPredNs + emaGpuBusyNs;
		}

		if (!estimated && waitEndNs > 0L) {
			long cpuLeadNs = arriveNs - waitEndNs;
			if (cpuLeadNs >= MIN_SAMPLE_NS && cpuLeadNs <= MAX_CPU_LEAD_NS) {
				if (frameHadGameTick) {
					if (!hasCpuLeadTick) {
						emaCpuLeadTickNs = cpuLeadNs;
						hasCpuLeadTick = true;
					} else {
						long clamped = Math.min(cpuLeadNs, Math.max(2_000_000L, emaCpuLeadTickNs << 1));
						// p75-biased EMA: react faster upward (1/4) than downward (1/8) so tick frames don't under-predict CPU lead.
						emaCpuLeadTickNs = clamped > emaCpuLeadTickNs
							? ((emaCpuLeadTickNs * 3L + clamped) >>> 2)
							: ((emaCpuLeadTickNs * 7L + clamped) >>> 3);
					}
				} else {
					if (!hasCpuLeadNonTick) {
						emaCpuLeadNonTickNs = cpuLeadNs;
						hasCpuLeadNonTick = true;
					} else {
						long clamped = Math.min(cpuLeadNs, Math.max(1_500_000L, emaCpuLeadNonTickNs << 1));
						// A delayed submit can already raise the idle safety margin. Limit its
						// influence on input timing until a second measured non-tick overrun.
						if (hasGpuTiming && !lastNonTickOverGpuBudget && emaCpuLeadNonTickNs < emaGpuBusyNs) {
							clamped = Math.min(clamped, emaGpuBusyNs);
						}
						emaCpuLeadNonTickNs = clamped > emaCpuLeadNonTickNs
							? ((emaCpuLeadNonTickNs * 3L + clamped) >>> 2)
							: ((emaCpuLeadNonTickNs * 7L + clamped) >>> 3);
					}
					lastNonTickOverGpuBudget = hasGpuTiming && cpuLeadNs > emaGpuBusyNs;
				}
			}
		}

		if (!hasGpuTiming) {
			long cap = Math.min(FALLBACK_MAX_DELAY_NS, Math.max(60_000L, emaCpuLeadNonTickNs >>> 1));
			if (!prevDoneAtSubmit) {
				fallbackDelayNs = Math.min(cap, fallbackDelayNs + FALLBACK_UP_NS);
			} else if (fallbackDelayNs > 0L) {
				fallbackDelayNs = Math.max(0L, fallbackDelayNs - FALLBACK_DOWN_NS);
			}
		}
	}

	/**
	 * Computes how long (nanoseconds) to wait <em>before</em> {@code pollEvents()} on the upcoming
	 * frame. Returns {@code 0} immediately when the previous GPU submission is already complete
	 * (CPU-bound, VSync, or frame-capped) or when the idle-gap safety governor is cooling down.
	 */
	public long computePreInputWaitNs(long nowNs, boolean nextFrameIsTick, boolean prevGpuFrameDone) {
		if (prevGpuFrameDone) observeGpuCompletion();
		if (lastSubmitComplete || lastArriveNs <= 0L) {
			return 0L;
		}
		if (governorSuspendUntilNs != 0L && nowNs < governorSuspendUntilNs) {
			return 0L;
		}
		if (hasGpuTiming) {
			long gpuEndPred = predictedGpuEndNs > lastArriveNs
				? predictedGpuEndNs
				: Math.max(lastArriveNs, lastAwaitBlockReturnNs) + emaGpuBusyNs;
			long cpuLeadPred = nextFrameIsTick
				? Math.max(emaCpuLeadTickNs, emaCpuLeadNonTickNs)
				: emaCpuLeadNonTickNs;
			long targetWakeNs = gpuEndPred - cpuLeadPred - marginNs;
			long waitNs = targetWakeNs - nowNs;
			if (waitNs <= 0L) {
				return 0L;
			}
			return Math.min(waitNs, emaGpuBusyNs);
		}
		if (fallbackDelayNs <= 0L) {
			return 0L;
		}
		long elapsed = nowNs - lastArriveNs;
		long remaining = fallbackDelayNs - Math.max(0L, elapsed);
		return remaining > 0L ? remaining : 0L;
	}

	/** A signalled timeline supersedes even a pending worker timestamp for this submit. */
	public void observeGpuCompletion() {
		lastSubmitComplete = true;
		predictedGpuEndNs = 0L;
		preStepPredictedGpuEndNs = 0L;
	}

	public long marginNs() { return marginNs; }
	public long estimatedGpuBusyNs() { return hasGpuTiming ? emaGpuBusyNs : 0L; }
	public boolean isGovernorSuspended(long nowNs) { return governorSuspendUntilNs != 0L && nowNs < governorSuspendUntilNs; }
}
