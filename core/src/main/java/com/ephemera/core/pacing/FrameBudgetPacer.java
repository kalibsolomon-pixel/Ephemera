package com.ephemera.core.pacing;

/**
 * Pure-Java frame-budget and terrain-upload pacer.
 *
 * <p>Separates pure CPU frame work time from pacer sleep time (whether pacing is owned by Aurora
 * Client or by Ephemera itself), computes rolling frame-time jitter (EWMA mean absolute deviation),
 * and calculates a dynamic per-frame terrain upload budget so chunk streaming and Vulkan mesh
 * uploads never push frames past their pacing deadline or tank 1% / 0.1% low FPS.
 */
public final class FrameBudgetPacer {
	public enum PacerOwner {
		VANILLA,
		EPHEMERA,
		AURORA
	}

	private static final long MIN_UPLOAD_BUDGET_NS = 500_000L;       // 0.5 ms floor
	private static final long MAX_SAMPLE_NS = 250_000_000L;          // ignore pause/loading spikes > 250 ms
	private static final long EXTERNAL_STALE_NS = 2_000_000_000L;    // 2 s timeout if Aurora stops reporting

	private PacerOwner owner = PacerOwner.VANILLA;
	private int effectiveTargetFps;

	// External (Aurora) coordination state
	private boolean externalOwnsWait;
	private int externalTargetFps;
	private long externalReportNs;

	// Frame timing & jitter estimators (nanoseconds)
	private long lastFrameStartNs;
	private long currentFrameWorkStartNs;
	private double ewmaFrameNs;
	private double ewmaWorkNs;
	private long optionalAllowanceNs = Long.MAX_VALUE;
	private long priorOptionalNs;

	/** Called before queued packets. Excludes simulation, input and mandatory GPU waits. */
	public void beginOptionalWork(int ticksDue, boolean eligible) {
		priorOptionalNs = 0;
		optionalAllowanceNs = Long.MAX_VALUE;
		if (!eligible || ticksDue > 1 || completedFrames < 8 || ewmaWorkNs <= 0 || ewmaWorkNs > 4_000_000) return;
		long floor = ticksDue == 1 ? 100_000L : 150_000L;
		long allowance = Math.max(floor, Math.round(ewmaWorkNs * (ticksDue == 1 ? 0.25 : 0.40)));
		optionalAllowanceNs = Math.min(allowance, 1_500_000L);
	}

	public boolean sharingOptionalWork() { return optionalAllowanceNs != Long.MAX_VALUE; }

	public long remainingOptionalNs() {
		if (!sharingOptionalWork()) return Long.MAX_VALUE;
		return Math.max(0L, optionalAllowanceNs - priorOptionalNs - frameStreamingSpentNs);
	}

	/** Charge work done before the first snapshot. Late re-entry can only tighten the existing slice. */
	public void chargeOptional(long elapsedNs) {
		if (!sharingOptionalWork() || elapsedNs <= 0) return;
		priorOptionalNs += Math.min(elapsedNs, optionalAllowanceNs);
		if (frameStreamingDeadlineSet) {
			frameStreamingBudgetNs = Math.min(frameStreamingBudgetNs, Math.max(0, optionalAllowanceNs - priorOptionalNs));
		}
	}
	private double ewmaDrawTailNs;
	private long firstStreamingStartNs;
	private double ewmaJitterNs;
	// Non-streaming jitter attribution: separates chunk-streaming bursts from unrelated frame jitter
	// so heavy chunk flight never triggers the 35% jitter self-throttle when backlog is highest.
	private double ewmaNonStreamingFrameNs;
	private double ewmaNonStreamingJitterNs;
	// Running average of throttled streaming items per frame (backlog debt) so uncapped streaming
	// gently widens when falling behind instead of letting holes accumulate during fast flight.
	private double ewmaBacklogDebt;
	private long throttledUploadCount;
	private long completedFrames;
	private long frameSequence;
	private long drainStagingFrame = -1;
	private long reserveUploadFrame = -1;

	// Unified per-frame chunk-streaming budget shared across section snapshots and Vulkan mesh uploads.
	// Uncapped frames budget ACTUAL streaming work spent (so unrelated CPU work between stages never
	// starves Vulkan mesh uploads); capped frames ALSO enforce a hard display-period wall-clock deadline.
	private static final long UNCAPPED_STREAMING_MIN_BUDGET_NS = 1_000_000L;    // 1.0 ms floor so bursts finish without breaking plan reuse
	private static final long UNCAPPED_STREAMING_MAX_BUDGET_NS = 2_500_000L;    // 2.5 ms ceiling to bound giant avalanches
	private static final long UNCAPPED_STREAMING_SLOW_CEIL_NS = 3_500_000L;     // slow-PC (<250 FPS) scaling ceiling
	private static final long UNCAPPED_BACKLOG_EXTRA_CEIL_NS = 1_000_000L;      // up to +1.0 ms extra ceiling under sustained backlog
	private static final double BACKLOG_DEBT_FULL_SCALE = 64.0;                 // 64 throttled sections/frame -> full +60% boost
	private static final double UNCAPPED_SLOW_WORK_THRESHOLD_NS = 4_000_000.0;  // 4.0 ms typical frame work
	private static final double UNCAPPED_JITTER_TIGHTEN_NS = 800_000.0;         // tighten above 0.8 ms MAD
	private boolean frameStreamingDeadlineSet;
	private long frameStreamingBudgetNs;
	private long frameStreamingSpentNs;
	private long frameStreamingDeadlineNs;
	private long frameLatchedPresentTargetNs;
	private long lastCadenceRefNs;
	private int frameStreamingItemsDone;
	private int frameStreamingThrottled;
	// Snapshot and upload timers already read the clock at completion. Reuse that
	// timestamp so even a short task crossing the cutoff stops the next admission.
	// The counters bound clock reads for callers without completion timestamps.
	private static final long CLOCK_UNSET = Long.MIN_VALUE;
	private long frameStreamingClockNs = CLOCK_UNSET;
	private long frameStreamingSpentAtClockNs;
	private int frameStreamingItemsAtClock = -1;

	public void reset() {
		drainStagingFrame = -1;
		reserveUploadFrame = -1;
		lastFrameStartNs = 0L;
		currentFrameWorkStartNs = 0L;
		lastCadenceRefNs = 0L;
		ewmaFrameNs = 0.0;
		ewmaWorkNs = 0.0;
		ewmaDrawTailNs = 0.0;
		ewmaJitterNs = 0.0;
		ewmaNonStreamingFrameNs = 0.0;
		ewmaNonStreamingJitterNs = 0.0;
		ewmaBacklogDebt = 0.0;
		throttledUploadCount = 0L;
		completedFrames = 0L;
		resetFrameStreaming();
	}

	private void resetFrameStreaming() {
		frameStreamingDeadlineSet = false;
		firstStreamingStartNs = 0L;
		frameStreamingBudgetNs = 0L;
		frameStreamingSpentNs = 0L;
		frameStreamingDeadlineNs = Long.MAX_VALUE;
		frameLatchedPresentTargetNs = 0L;
		frameStreamingItemsDone = 0;
		frameStreamingThrottled = 0;
		frameStreamingClockNs = CLOCK_UNSET;
		frameStreamingSpentAtClockNs = 0L;
		frameStreamingItemsAtClock = -1;
	}

	/**
	 * Latches the active frame's canonical Stage 2 present deadline so capped chunk streaming
	 * never budgets work past {@code targetPresentNs - safetyCushionNs}.
	 */
	public void setLatchedPresentTargetNs(long targetPresentNs) {
		this.frameLatchedPresentTargetNs = targetPresentNs;
	}

	/**
	 * Records canonical present-to-present cadence timestamps so {@link #jitterMs()} reflects
	 * actual presentation stability rather than intentional Stage 1 tick-wake shifts.
	 */
	public void observeCadenceTimestamp(long presentNs) {
		if (lastCadenceRefNs != 0L) {
			long dt = presentNs - lastCadenceRefNs;
			if (dt > 0L && dt <= MAX_SAMPLE_NS) {
				if (ewmaFrameNs == 0.0) {
					ewmaFrameNs = dt;
					ewmaJitterNs = 0.0;
				} else {
					double diff = Math.abs(dt - ewmaFrameNs);
					ewmaFrameNs = ewmaFrameNs * 0.90 + dt * 0.10;
					ewmaJitterNs = ewmaJitterNs * 0.88 + diff * 0.12;
				}
				updateNonStreamingJitter(dt, frameStreamingSpentNs);
			}
		}
		lastCadenceRefNs = presentNs;
	}

	private void updateNonStreamingJitter(long frameDtNs, long streamingSpentNs) {
		long nonStream = Math.max(0L, frameDtNs - Math.max(0L, streamingSpentNs));
		if (ewmaNonStreamingFrameNs == 0.0) {
			ewmaNonStreamingFrameNs = nonStream;
			ewmaNonStreamingJitterNs = 0.0;
		} else {
			double diff = Math.abs(nonStream - ewmaNonStreamingFrameNs);
			ewmaNonStreamingFrameNs = ewmaNonStreamingFrameNs * 0.90 + nonStream * 0.10;
			ewmaNonStreamingJitterNs = ewmaNonStreamingJitterNs * 0.88 + diff * 0.12;
		}
	}

	/**
	 * Drops the present-anchored cadence reference so {@link #beginFrameWork(long)} resumes
	 * driving {@code ewmaFrameNs} / {@code ewmaJitterNs}. Call on every frame that is not
	 * two-stage capped (uncapped, VSync, Aurora, pacer disabled, frame-head fallback); otherwise
	 * one capped frame would freeze both estimates.
	 */
	public void clearCadence() {
		lastCadenceRefNs = 0L;
	}

	/** Remaining streaming headroom in nanoseconds for admission checks (always >= 0). */
	public long remainingStreamingHeadroomNs(long nowNs) {
		if (!frameStreamingDeadlineSet) {
			return Long.MAX_VALUE;
		}
		long bySpent = Math.max(0L, frameStreamingBudgetNs - frameStreamingSpentNs);
		if (frameStreamingDeadlineNs == Long.MAX_VALUE) {
			return bySpent;
		}
		return Math.min(bySpent, Math.max(0L, frameStreamingDeadlineNs - nowNs));
	}

	/**
	 * Estimated remaining frame-period headroom for pre-render work (such as {@code runTick}
	 * packet pacing) before {@code resolveStreamingDeadlineNs} runs later in the frame.
	 * Returns {@code Long.MAX_VALUE} when uncapped.
	 */
	public long remainingCappedPeriodHeadroomNs(long nowNs) {
		int targetFps = effectiveTargetFps;
		if (targetFps <= 0) {
			return Long.MAX_VALUE;
		}
		long periodNs = 1_000_000_000L / targetFps;
		long safetyCushionNs = Math.min(1_500_000L, Math.max(400_000L, periodNs / 6L));
		long reserveWorkNs = Math.max(0L, Math.round(ewmaWorkNs));
		if (frameLatchedPresentTargetNs > 0L) {
			// Two-stage pacing already slept past idle slack before frame work began, so
			// (frameLatchedPresentTargetNs - nowNs) is the active work window, not a full period.
			// Bound by both full-period non-work headroom and actual time remaining before the
			// Stage-2 present cushion instead of subtracting ewmaWorkNs twice.
			long twoStageCushionNs = Math.min(350_000L, Math.max(150_000L, periodNs / 12L));
			long byPresent = Math.max(0L, (frameLatchedPresentTargetNs - nowNs) - twoStageCushionNs);
			long byPeriod = Math.max(0L, periodNs - reserveWorkNs - safetyCushionNs);
			return Math.min(byPresent, byPeriod);
		}
		long remainingPeriodNs;
		if (currentFrameWorkStartNs != 0L) {
			remainingPeriodNs = Math.max(0L, (currentFrameWorkStartNs + periodNs) - nowNs);
		} else {
			remainingPeriodNs = periodNs;
		}
		return Math.max(0L, remainingPeriodNs - reserveWorkNs - safetyCushionNs);
	}

	/** Called by Aurora Client via the {@code ephemera:frame_pacer} ObjectShare bridge at frame head. */
	public void reportExternalPacer(boolean ownsWait, int targetFps, long waitDurationNs, long nowNs) {
		this.externalOwnsWait = ownsWait;
		this.externalTargetFps = Math.max(0, targetFps);
		this.externalReportNs = nowNs;
		if (ownsWait) {
			this.owner = PacerOwner.AURORA;
			this.effectiveTargetFps = this.externalTargetFps;
		}
	}

	/** True when Aurora Client recently reported that it owns frame-sleep pacing. */
	public boolean isExternalPacerActive(long nowNs) {
		return externalOwnsWait && externalReportNs != 0L && (nowNs - externalReportNs) <= EXTERNAL_STALE_NS;
	}

	/** Returns the active target FPS known from either Aurora or Ephemera (0 if uncapped). */
	public int effectiveTargetFps(long nowNs, int localTargetFps) {
		if (isExternalPacerActive(nowNs)) {
			if (externalTargetFps > 0 && localTargetFps > 0) {
				return Math.min(externalTargetFps, localTargetFps);
			}
			return externalTargetFps > 0 ? externalTargetFps : localTargetFps;
		}
		return Math.max(0, localTargetFps);
	}

	public void setActiveOwner(PacerOwner owner, int targetFps) {
		if (this.owner != owner || this.effectiveTargetFps != targetFps) {
			ewmaDrawTailNs = 0.0;
		}
		this.owner = owner;
		this.effectiveTargetFps = Math.max(0, targetFps);
	}

	/**
	 * Marks the beginning of active frame work (immediately after any frame-head pacer wait).
	 */
	public void beginFrameWork(long nowNs) {
		// Fold the just-finished frame's streaming spend and throttled count before resetting.
		long finishedStreamingSpentNs = frameStreamingSpentNs;
		ewmaBacklogDebt = ewmaBacklogDebt * 0.80 + frameStreamingThrottled * 0.20;
		// When present-anchored cadence timestamps are being supplied (two-stage pacing), let
		// observeCadenceTimestamp() drive ewmaFrameNs / ewmaJitterNs so intentional Stage 1 early
		// wakeups on 20 Hz tick frames never inflate jitter estimates.
		if (lastCadenceRefNs == 0L && lastFrameStartNs != 0L) {
			long dt = nowNs - lastFrameStartNs;
			if (dt > 0L && dt <= MAX_SAMPLE_NS) {
				if (ewmaFrameNs == 0.0) {
					ewmaFrameNs = dt;
					ewmaJitterNs = 0.0;
				} else {
					double diff = Math.abs(dt - ewmaFrameNs);
					ewmaFrameNs = ewmaFrameNs * 0.90 + dt * 0.10;
					ewmaJitterNs = ewmaJitterNs * 0.88 + diff * 0.12;
				}
				updateNonStreamingJitter(dt, finishedStreamingSpentNs);
			}
		}
		lastFrameStartNs = nowNs;
		currentFrameWorkStartNs = nowNs;
		// Unconditional frame sequence for per-frame stamping (completedFrames only advances when
		// work fits the sample cap, so it can stall across > 250 ms world-load hitch frames).
		frameSequence++;
		optionalAllowanceNs = Long.MAX_VALUE;
		priorOptionalNs = 0;
		resetFrameStreaming();
	}

	/**
	 * Marks the end of active CPU frame work (before post-swap wait / after renderFrame).
	 */
	public void endFrameWork(long nowNs) {
		endFrameWork(nowNs, 0L);
	}

	/** Input pacing happens before streaming. Exclude it from CPU cost while preserving
	 * wall time for the current frame's upload deadline and the measured draw tail. */
	public void endFrameWork(long nowNs, long inputWaitNs) {
		if (currentFrameWorkStartNs == 0L) {
			return;
		}
		long work = nowNs - currentFrameWorkStartNs - inputWaitNs;
		if (work > 0L && work <= MAX_SAMPLE_NS) {
			if (firstStreamingStartNs != 0L && frameLatchedPresentTargetNs > 0L && effectiveTargetFps > 0) {
				// Learn only the work still to come at the first streaming gate. Counting
				// uploads here too would progressively starve the next frame's streaming.
				long tail = nowNs - firstStreamingStartNs - frameStreamingSpentNs;
				if (tail > 0L && tail <= 1_000_000_000L / effectiveTargetFps) {
					ewmaDrawTailNs = ewmaDrawTailNs == 0.0 ? tail : ewmaDrawTailNs * 0.85 + tail * 0.15;
				}
			}
			if (ewmaWorkNs == 0.0) {
				ewmaWorkNs = work;
			} else {
				ewmaWorkNs = ewmaWorkNs * 0.85 + work * 0.15;
			}
			completedFrames++;
		}
		currentFrameWorkStartNs = 0L;
	}

	/**
	 * Computes the dynamic per-frame terrain streaming budget in nanoseconds.
	 *
	 * <p>Respects {@code configuredMaxMs}, and when an FPS cap is active (or recent frame jitter is
	 * elevated), automatically scales the budget to fit inside the remaining frame headroom so
	 * chunk streaming does not cause deadline misses. When capped, never inflates remaining
	 * headroom above what is actually left in the frame period.
	 */
	public long computeUploadBudgetNs(int configuredMaxMs, boolean adaptiveEnabled, long nowNs) {
		long configuredNs = Math.max(1, configuredMaxMs) * 1_000_000L;
		if (!adaptiveEnabled) {
			return configuredNs;
		}
		long budget = configuredNs;

		// 1. Respect target frame period headroom when FPS-capped (by Aurora or Ephemera).
		int targetFps = effectiveTargetFps;
		if (targetFps > 0) {
			long periodNs = 1_000_000_000L / targetFps;
			long elapsedWorkNs = currentFrameWorkStartNs != 0L ? Math.max(0L, nowNs - currentFrameWorkStartNs) : 0L;
			long baselineWorkNs = Math.max(elapsedWorkNs, Math.round(ewmaWorkNs));
			// Reserve 15% of frame period (clamped to [0.4 ms, 1.5 ms]) for remaining draw + swap + spin.
			long safetyCushionNs = Math.min(1_500_000L, Math.max(400_000L, periodNs / 6L));
			long headroomNs = Math.max(0L, periodNs - baselineWorkNs - safetyCushionNs);
			long capByPeriod = Math.min(periodNs / 3L, headroomNs);
			if (ewmaBacklogDebt > 0.5 && headroomNs > capByPeriod) {
				// On capped frames, allow backlog boost ONLY from genuinely remaining period headroom
				// (never pushing past safetyCushionNs or Stage 2 present deadlines).
				double debtFrac = Math.min(1.0, ewmaBacklogDebt / BACKLOG_DEBT_FULL_SCALE);
				long boostedCap = Math.min(headroomNs, Math.round(capByPeriod * (1.0 + 0.5 * debtFrac)));
				capByPeriod = boostedCap;
			}
			budget = Math.min(budget, capByPeriod);
			// 2. If non-streaming jitter is high (> 1.5 ms MAD), gently tighten non-urgent streaming by 35%.
			if (ewmaNonStreamingJitterNs > 1_500_000.0) {
				budget = (budget * 65L) / 100L;
			}
			return Math.max(0L, budget);
		} else if (ewmaWorkNs > 0.0) {
			// Uncapped: cap streaming to 35% of typical frame work so chunk streaming never doubles frame time.
			long smoothCap = Math.max(MIN_UPLOAD_BUDGET_NS, Math.round(ewmaWorkNs * 0.35));
			budget = Math.min(budget, smoothCap);
		}

		// 2. If non-streaming jitter is high (> 1.5 ms MAD), gently tighten non-urgent uploads by 35%.
		if (ewmaNonStreamingJitterNs > 1_500_000.0) {
			budget = Math.max(MIN_UPLOAD_BUDGET_NS, (budget * 65L) / 100L);
		}

		return Math.max(MIN_UPLOAD_BUDGET_NS, budget);
	}

	/**
	 * Latches ONE shared chunk-streaming budget for the active frame so section snapshots and
	 * Vulkan mesh uploads spend from the same budget instead of stacking independent budgets.
	 *
	 * <p>On uncapped frames, returns {@code Long.MAX_VALUE} for the wall-clock hard deadline and
	 * gates both stages by actual cumulative streaming work ({@link #frameStreamingSpentNs}) against
	 * {@link #frameStreamingBudgetNs} so unrelated CPU work between stages never starves GPU uploads.
	 * On FPS-capped frames, ALSO latches a hard wall-clock deadline inside the frame period.
	 *
	 * @param maxBudgetNs optional ceiling (e.g. capture-mode clamp), or {@code Long.MAX_VALUE}
	 * @return hard wall-clock {@code System.nanoTime()} deadline for capped frames, or {@code Long.MAX_VALUE}
	 */
	public long resolveStreamingDeadlineNs(int configuredMaxMs, boolean adaptiveEnabled, long maxBudgetNs, long nowNs) {
		if (!adaptiveEnabled) {
			return Long.MAX_VALUE;
		}
		// Refresh on stage re-entry too, after any intervening draw work.
		refreshStreamingClock(nowNs);
		if (!frameStreamingDeadlineSet) {
			firstStreamingStartNs = nowNs;
			int targetFps = effectiveTargetFps;
			long computed;
			if (targetFps > 0) {
				computed = computeUploadBudgetNs(configuredMaxMs, true, nowNs);
			} else {
				long configuredNs = Math.max(1, configuredMaxMs) * 1_000_000L;
				// Scale smoothly with typical frame work (1.0 ms floor, 2.5 ms ceiling) so chunk bursts
				// finish without breaking regional plan reuse. Slow PCs (> 4 ms typical work) get a gently
				// wider ceiling up to 3.5 ms, and sustained streaming backlog widens up to +60% / +1 ms.
				double debtFrac = Math.min(1.0, ewmaBacklogDebt / BACKLOG_DEBT_FULL_SCALE);
				long ceiling = UNCAPPED_STREAMING_MAX_BUDGET_NS;
				if (ewmaWorkNs > UNCAPPED_SLOW_WORK_THRESHOLD_NS) {
					ceiling = Math.max(ceiling, Math.min(UNCAPPED_STREAMING_SLOW_CEIL_NS, Math.round(ewmaWorkNs * 0.25)));
				}
				ceiling += Math.round(UNCAPPED_BACKLOG_EXTRA_CEIL_NS * debtFrac);
				long scaled = ewmaWorkNs > 0.0
					? Math.max(UNCAPPED_STREAMING_MIN_BUDGET_NS,
						Math.min(ceiling, Math.round(ewmaWorkNs * 0.45 * (1.0 + 0.6 * debtFrac))))
					: Math.min(configuredNs, ceiling);
				computed = Math.min(configuredNs, scaled);
				if (ewmaNonStreamingJitterNs > UNCAPPED_JITTER_TIGHTEN_NS) {
					long tightened = Math.max(UNCAPPED_STREAMING_MIN_BUDGET_NS, (computed * 65L) / 100L);
					computed = Math.min(computed, tightened);
				}
				// A packet burst or a slow tick may have spent more than an entire
				// ordinary frame before the first snapshot. Keep a progress slice,
				// without charging unrelated work between snapshots and uploads.
				if (completedFrames >= 8 && currentFrameWorkStartNs != 0
						&& nowNs - currentFrameWorkStartNs > Math.max(2_000_000L, ewmaFrameNs * 1.5)) {
					computed = Math.min(computed, MIN_UPLOAD_BUDGET_NS);
				}
			}
			long clamped = Math.min(remainingOptionalNs(), Math.max(0L, Math.min(computed, maxBudgetNs)));
			frameStreamingBudgetNs = clamped;
			frameStreamingDeadlineNs = targetFps > 0
				? Math.min(nowNs + clamped, cappedPeriodDeadlineNs(nowNs, targetFps))
				: Long.MAX_VALUE;
			if (frameLatchedPresentTargetNs > 0L && targetFps > 0) {
				// Stage 1 already spent most of the period. Limit cumulative streaming work
				// without moving the hard deadline earlier for uploads after the draw work.
				long remaining = frameLatchedPresentTargetNs - nowNs - Math.round(ewmaDrawTailNs);
				frameStreamingBudgetNs = Math.min(clamped, Math.max(0L, remaining));
			}
			frameStreamingDeadlineSet = true;
		}
		return frameStreamingDeadlineNs;
	}

	private void refreshStreamingClock(long nowNs) {
		frameStreamingClockNs = nowNs;
		frameStreamingItemsAtClock = frameStreamingItemsDone;
		frameStreamingSpentAtClockNs = frameStreamingSpentNs;
	}

	/**
	 * Reads the current deadline, or the capped frame's outer deadline before streaming begins.
	 * Early work can respect present timing while leaving snapshots and uploads their own budget.
	 */
	public long peekStreamingDeadlineNs(long nowNs) {
		return frameStreamingDeadlineSet
			? frameStreamingDeadlineNs
			: cappedPeriodDeadlineNs(nowNs, effectiveTargetFps);
	}

	/** Keep the first player edit immediate. Subsequent section rebuilds share the
	 * current frame's remaining slack and at most a quarter of its period. */
	public boolean allowAdditionalSyncCompile(long startNs, long nowNs) {
		long limit = effectiveTargetFps > 0 ? Math.min(2_000_000L, 250_000_000L / effectiveTargetFps) : 1_000_000L;
		return nowNs - startNs < limit && nowNs < cappedPeriodDeadlineNs(nowNs, effectiveTargetFps);
	}

	private long cappedPeriodDeadlineNs(long nowNs, int targetFps) {
		if (targetFps <= 0) {
			return Long.MAX_VALUE;
		}
		long periodNs = 1_000_000_000L / targetFps;
		if (frameLatchedPresentTargetNs > 0L) {
			// Stage 1 already slept away idle slack. Only reserve the Stage 2 spin cushion.
			long cushionNs = Math.min(350_000L, Math.max(150_000L, periodNs / 12L));
			return Math.max(nowNs, frameLatchedPresentTargetNs - cushionNs);
		}
		if (currentFrameWorkStartNs != 0L) {
			long cushionNs = Math.min(1_500_000L, Math.max(400_000L, periodNs / 6L));
			return Math.max(nowNs, currentFrameWorkStartNs + periodNs - cushionNs);
		}
		return Long.MAX_VALUE;
	}

	/**
	 * Capped frames use the latest completion time. If only durations are available,
	 * the work since that reading is a lower bound on elapsed time. Refresh after
	 * eight untimed items or 250 us to also account for gaps between those items.
	 */
	private boolean pastHardDeadline() {
		long hardDeadline = frameStreamingDeadlineNs;
		if (hardDeadline == Long.MAX_VALUE) {
			return false;
		}
		long clock = frameStreamingClockNs;
		// Normal render path: every completed item supplied its own timestamp.
		if (frameStreamingItemsAtClock == frameStreamingItemsDone) return clock >= hardDeadline;
		long spentSinceClock = frameStreamingSpentNs - frameStreamingSpentAtClockNs;
		if (clock != CLOCK_UNSET && (clock >= hardDeadline || spentSinceClock >= hardDeadline - clock)) {
			return true;
		}
		if (clock == CLOCK_UNSET
			|| frameStreamingItemsDone - frameStreamingItemsAtClock >= 8
			|| spentSinceClock >= 250_000L) {
			clock = System.nanoTime();
			refreshStreamingClock(clock);
		}
		return clock >= hardDeadline;
	}

	/**
	 * Fast check for whether the shared streaming budget still has unspent headroom for the
	 * snapshot stage (stopping at 75% of the shared budget when {@code reserveGpuUploadSlice} is
	 * true to leave room for terrain uploads later in the frame).
	 */
	public boolean hasSnapshotStreamingHeadroom(boolean reserveGpuUploadSlice) {
		if (!frameStreamingDeadlineSet) {
			return true;
		}
		long cap = reserveGpuUploadSlice ? (frameStreamingBudgetNs * 3L) / 4L : frameStreamingBudgetNs;
		if (frameStreamingSpentNs >= cap) {
			return false;
		}
		return !pastHardDeadline();
	}

	/**
	 * Snapshot-stage gate respecting both the shared budget (optionally leaving 25% reserved for
	 * terrain uploads within the same single frame budget) and the nearby priority floor.
	 */
	public boolean allowSnapshotStreamingWork(int priorityFloor, boolean reserveGpuUploadSlice) {
		if (!frameStreamingDeadlineSet) {
			return true;
		}
		if (pastHardDeadline()) {
			// On FPS-capped frames whose deadline has already elapsed, allow at most 1 item so streaming
			// never starves without letting priorityFloor > 1 pile extra latency onto a late frame.
			if (frameStreamingItemsDone == 0) {
				return true;
			}
			throttledUploadCount++;
			frameStreamingThrottled++;
			return false;
		}
		int minItems = Math.max(1, priorityFloor);
		if (frameStreamingItemsDone < minItems) {
			return true;
		}
		long cap = reserveGpuUploadSlice ? (frameStreamingBudgetNs * 3L) / 4L : frameStreamingBudgetNs;
		if (frameStreamingSpentNs >= cap) {
			throttledUploadCount++;
			frameStreamingThrottled++;
			return false;
		}
		return true;
	}

	/**
	 * Fast-path check for whether a streaming stage (section snapshot or Vulkan mesh upload) may
	 * process another non-urgent item under the shared frame budget. Zero {@code System.nanoTime()}
	 * calls on uncapped frames; checks the cached wall-clock hard deadline only on FPS-capped frames.
	 */
	public boolean allowStreamingWork(int priorityFloor) {
		if (!frameStreamingDeadlineSet) {
			return true;
		}
		if (pastHardDeadline()) {
			if (frameStreamingItemsDone == 0) {
				return true;
			}
			throttledUploadCount++;
			frameStreamingThrottled++;
			return false;
		}
		int minItems = Math.max(1, priorityFloor);
		if (frameStreamingItemsDone < minItems) {
			return true;
		}
		if (frameStreamingSpentNs >= frameStreamingBudgetNs) {
			throttledUploadCount++;
			frameStreamingThrottled++;
			return false;
		}
		return true;
	}

	/**
	 * Deterministic-clock check used by unit tests and explicit-timestamp callers.
	 */
	public boolean allowStreamingWork(long nowNs, long deadlineNs, int priorityFloor) {
		if (!frameStreamingDeadlineSet && deadlineNs == Long.MAX_VALUE) {
			return true;
		}
		if (deadlineNs != Long.MAX_VALUE && nowNs >= deadlineNs) {
			if (frameStreamingItemsDone == 0) {
				return true;
			}
			throttledUploadCount++;
			frameStreamingThrottled++;
			return false;
		}
		int minItems = Math.max(1, priorityFloor);
		if (frameStreamingItemsDone < minItems) {
			return true;
		}
		if (frameStreamingDeadlineSet && frameStreamingSpentNs >= frameStreamingBudgetNs) {
			throttledUploadCount++;
			frameStreamingThrottled++;
			return false;
		}
		return true;
	}

	/**
	 * True when every remaining non-player section snapshot in this frame is guaranteed to be
	 * denied (both snapshot headroom is spent and {@code maxPriorityFloor} has been met, or the
	 * hard deadline has already passed with at least one item completed). Both conditions are
	 * monotonically sticky within a frame, so callers can latch this boolean and skip per-section
	 * distance/budget checks for the tail of {@code visibleSections}.
	 */
	public boolean isSnapshotBudgetExhausted(int maxPriorityFloor, boolean reserveGpuUploadSlice) {
		if (!frameStreamingDeadlineSet) {
			return false;
		}
		if (pastHardDeadline()) {
			return frameStreamingItemsDone >= 1;
		}
		int minItems = Math.max(1, maxPriorityFloor);
		if (frameStreamingItemsDone < minItems) {
			return false;
		}
		long cap = reserveGpuUploadSlice ? (frameStreamingBudgetNs * 3L) / 4L : frameStreamingBudgetNs;
		return frameStreamingSpentNs >= cap;
	}

	/** Records one throttled non-player snapshot skipped via the latched fast path. */
	public void recordSnapshotThrottled() {
		throttledUploadCount++;
		frameStreamingThrottled++;
	}

	/** Keep elapsed work separate from the wall clock, including any gaps between tasks. */
	public void recordStreamingWork(long startNs, long endNs) {
		recordStreamingWork(endNs - startNs);
		if (frameStreamingDeadlineNs != Long.MAX_VALUE) refreshStreamingClock(endNs);
	}

	/** Duration-only fallback for callers without an absolute completion timestamp. */
	public void recordStreamingWork(long elapsedNs) {
		frameStreamingItemsDone++;
		if (elapsedNs > 0L) {
			frameStreamingSpentNs += elapsedNs;
		}
	}

	/** Records one completed non-urgent chunk-streaming item without an explicit duration. */
	public void recordStreamingWork() {
		frameStreamingItemsDone++;
	}

	public long frameStreamingSpentNs() {
		return frameStreamingSpentNs;
	}

	public int frameStreamingItemsDone() {
		return frameStreamingItemsDone;
	}

	public int frameStreamingThrottled() {
		return frameStreamingThrottled;
	}

	public long frameStreamingBudgetNs() {
		return frameStreamingBudgetNs;
	}

	/**
	 * Returns true if another terrain section may be uploaded this frame. Always allows at least
	 * one section ({@code uploadedSoFar == 0}) so terrain streaming can never starve.
	 */
	public boolean allowSectionUpload(int uploadedSoFar, long uploadElapsedNs, long budgetNs) {
		if (uploadedSoFar <= 0) {
			return true;
		}
		if (uploadElapsedNs < budgetNs) {
			return true;
		}
		throttledUploadCount++;
		return false;
	}

	public PacerOwner owner() {
		return owner;
	}

	public int effectiveTargetFps() {
		return effectiveTargetFps;
	}

	public double jitterMs() {
		return ewmaJitterNs / 1_000_000.0;
	}

	public double nonStreamingJitterMs() {
		return ewmaNonStreamingJitterNs / 1_000_000.0;
	}

	public double backlogDebt() {
		return ewmaBacklogDebt;
	}

	public double meanFrameMs() {
		return ewmaFrameNs / 1_000_000.0;
	}

	public long throttledUploadCount() {
		return throttledUploadCount;
	}

	public long completedFrames() {
		return completedFrames;
	}

	/**
	 * Unconditional per-frame counter that advances once per {@link #beginFrameWork(long)} even
	 * when the frame's measured work exceeds the sample cap (unlike {@link #completedFrames()}).
	 */
	public long frameSequence() {
		return frameSequence;
	}

	/** Stop feeding the append-only staging arena while its last handles retire. */
	public void requestStagingDrain() {
		drainStagingFrame = frameSequence + 1;
	}

	public boolean drainingStaging() {
		return frameSequence == drainStagingFrame;
	}

	/** Call only for real meshes still queued after upload. If most of the shared
	 * budget was spent, leave the last quarter for uploads on the next frame.
	 * Never extend the deadline or slow an urgent staging drain. */
	public void recordUploadBacklog() {
		if (effectiveTargetFps == 0 && frameStreamingBudgetNs > 0
				&& frameStreamingSpentNs >= frameStreamingBudgetNs * 3L / 4L) {
			reserveUploadFrame = frameSequence + 1;
		}
	}

	public boolean reserveUploadSlice(boolean vulkanMeshEngine) {
		// On capped frames the wall-clock deadline can expire during intervening
		// draw work. Preserve the existing capped policy even across cap changes.
		return vulkanMeshEngine || (effectiveTargetFps == 0 && frameSequence == reserveUploadFrame);
	}
}
