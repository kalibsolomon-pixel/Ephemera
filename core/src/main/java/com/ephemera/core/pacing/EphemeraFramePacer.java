package com.ephemera.core.pacing;

import java.util.concurrent.locks.LockSupport;

/**
 * Pure-Java precision frame pacer for Ephemera.
 *
 * <p>Key improvements over vanilla {@code FramerateLimiter}:
 * <ul>
 *   <li><b>Exact double-precision nanosecond cadence</b>: avoids integer-division drift at non-divisor
 *       refresh rates (e.g. 144 Hz, 165 Hz, 240 Hz, 360 Hz).</li>
 *   <li><b>Fast-attack / slow-decay adaptive park-overshoot estimator</b>: measures actual OS
 *       {@code LockSupport.parkNanos} wakeup overshoot and widens the spin reserve immediately when
 *       the OS timer granularity degrades (e.g. Windows 15.6 ms vs 0.5 ms timer ticks), then gently
 *       relaxes back down to save CPU when wakeup precision improves.</li>
 *   <li><b>Bounded interrupt-safe re-park + precision spin tail</b>: if {@code parkNanos} wakes
 *       early (spurious wakeup or Minecraft task unpark permit), retries within a fixed limit
 *       instead of busy-spinning for 10+ ms, then finishes with {@code Thread.onSpinWait()}.</li>
 *   <li><b>Anti-sawtooth soft phase recovery</b>: on mildly late frames (missed deadline by less
 *       than half a frame period), smoothly damps phase instead of forcing an artificially short
 *       recovery frame that causes long-short micro-stutter oscillation.</li>
 *   <li><b>Single-owner pre-frame / post-swap coordination</b>: guarantees a frame never sleeps
 *       twice and cleanly yields when an external pacer (such as Aurora Client) owns the wait.</li>
 * </ul>
 */
public final class EphemeraFramePacer {
	public enum HookPoint {
		NONE,
		FRAME_HEAD,
		PRE_PRESENT,
		POST_SWAP
	}

	/** Injectable clock/wait seam for deterministic unit testing. */
	public interface WaitOps {
		long nanoTime();
		void parkNanos(long nanos);
		void onSpinWait();
		boolean isInterrupted();

		/**
		 * True when {@code parkNanos} wakes through a sub-100 us precision source (Windows
		 * high-resolution waitable timer) rather than the coarse OS scheduler tick, letting the
		 * overshoot-estimate floor and reserve pad shrink so capped frames spin far less.
		 */
		default boolean preciseWakeSource() {
			return false;
		}

		/**
		 * Invoked once immediately before entering the final spin tail toward {@code deadlineNs}
		 * (never on Stage 1 input waits), so an off-thread present worker can be pre-woken
		 * before the exact present deadline arrives.
		 */
		default void beforeSpinTail(long deadlineNs) {}
	}

	private static final WaitOps SYSTEM_OPS = new WaitOps() {
		@Override public long nanoTime() { return System.nanoTime(); }
		@Override public void parkNanos(long nanos) { parkKeepingInterrupt(nanos); }
		@Override public void onSpinWait() { Thread.onSpinWait(); }
		@Override public boolean isInterrupted() { return Thread.currentThread().isInterrupted(); }
	};

	/**
	 * A thread whose interrupt flag is set cannot park, and nothing in the game ever clears the
	 * flag. Set it aside for the park so one interrupt neither lifts the FPS cap nor burns a core.
	 */
	public static void parkKeepingInterrupt(long nanos) {
		boolean interrupted = Thread.interrupted();
		LockSupport.parkNanos(nanos);
		if (interrupted) Thread.currentThread().interrupt();
	}

	private static final long MIN_RESERVE_NS = 200_000L;      // 200 us minimum spin tail
	private static final long CAPTURE_MIN_RESERVE_NS = 100_000L; // 100 us floor when yielding to capture encoders
	private static final long MAX_RESERVE_NS = 3_500_000L;    // 3.5 ms safety cap on overshoot reserve
	private static final long REPARK_EXTRA_MARGIN_NS = 750_000L;
	private static final long CAPTURE_REPARK_EXTRA_MARGIN_NS = 150_000L;
	private static final int MAX_REPARK_RETRIES = 16;
	private static final long MAX_INPUT_TAIL_NS = 500_000L;
	private static final long PRESENT_WORKER_LEAD_NS = 250_000L;
	private static final double MAX_WORK_FRACTION = 0.85;
	/** Longer pauses start a new schedule. */
	private static final long MAX_GRID_HITCH_NS = 250_000_000L;
	private static final long HIGH_REFRESH_PERIOD_NS = 8_333_333L; // 120 Hz
	private static final int VULKAN_SUBMIT_LEAD_US = 450;
	// A Stage 1 wake may trail the stable sample point by this much (park overshoot the Stage 2
	// slack absorbs) and still sample at it; later wakes are real lateness and sample wall time.
	private static final long STABLE_SAMPLE_LATE_TOLERANCE_NS = 250_000L;
	private static final double PRESENT_RECOVERY_START = 0.65;
	// Sub-ms tick-boundary rounding guard: if the next 20 Hz tick falls within 50 us past
	// targetPresent, wake early at tickWake so floating-point rounding never causes a missed tick.
	private static final long STABLE_TICK_TRIGGER_GUARD_NS = 50_000L;

	private final WaitOps ops;

	private int activeFps;
	private HookPoint activeOwner = HookPoint.NONE;
	// Deadlines are kept relative to originNs so the double keeps sub-nanosecond precision even
	// after multi-day uptime, where raw System.nanoTime() values exceed the 2^53 exact range.
	private long originNs;
	private double nextDeadlineNs;
	private long stage2TargetDeadlineNs;
	private boolean smoothRenderRecovery;
	private long stage1StableSampleNs;
	private long plannedInterpolationNs;
	private long interpolationNs;
	private long interpolationTargetNs;
	private long lastPresentStartNs;
	private boolean smoothPresentRecovery;

	// Fast-attack / slow-decay CPU work & present-block estimators (nanoseconds) for two-stage predictive pacing.
	private double nonTickWorkHighNs;
	private double previousRenderCostNs;
	private double previousTickCostNs;
	private double previousTickExtraNs;
	private double confirmedTickExtraNs;
	private long lastTickTargetNs;
	private double recentRenderFloorNs;
	private double preSpikeWorkNs;
	private long lastSpikeTargetNs;
	private double tickWorkHighNs;
	private long bufferedTickNs;
	private long previousTickWorkNs;
	private long bufferedTickTargetNs;
	private long bufferedInputWakeNs;
	private long expectedHeavyTickNs;
	private boolean advancedTickWake;
	private double presentBlockHighNs;
	private double preSpikePresentNs;

	private final RefreshLock refreshLock = new RefreshLock();
	/** Refreshes per frame while the cap divides the refresh rate, otherwise 0. */
	private int refreshDivisor;
	private boolean onRefreshGrid;
	private int lateScore;
	private boolean overloaded;

	// Fast-attack / slow-decay park overshoot estimate (nanoseconds).
	private double overshootEstimateNs = 350_000.0;

	public EphemeraFramePacer() {
		this(SYSTEM_OPS);
	}

	public EphemeraFramePacer(WaitOps ops) {
		this.ops = ops;
	}

	public void reset() {
		activeFps = 0;
		activeOwner = HookPoint.NONE;
		originNs = 0L;
		nextDeadlineNs = 0.0;
		stage2TargetDeadlineNs = 0L;
		smoothRenderRecovery = false;
		onRefreshGrid = overloaded = false;
		lateScore = 0;
		clearRecentCosts();
		preSpikeWorkNs = 0.0;
		lastSpikeTargetNs = 0L;
		stage1StableSampleNs = 0L;
		plannedInterpolationNs = 0L;
		interpolationNs = 0L;
		interpolationTargetNs = 0L;
		bufferedTickNs = 0L;
		previousTickWorkNs = 0L;
		bufferedInputWakeNs = 0L;
		expectedHeavyTickNs = 0L;
		advancedTickWake = false;
		lastPresentStartNs = 0L;
		smoothPresentRecovery = false;
	}

	private void clearRecentCosts() {
		previousRenderCostNs = recentRenderFloorNs = 0.0;
		preSpikePresentNs = 0.0;
		clearRecentTicks();
	}

	private void clearRecentTicks() {
		lastTickTargetNs = 0L;
		previousTickCostNs = 0.0;
		previousTickExtraNs = confirmedTickExtraNs = 0.0;
	}

	/** Display clock for {@link #followRefresh}. Its owner feeds it raster positions. */
	public RefreshLock refreshLock() {
		return refreshLock;
	}

	/**
	 * Before Stage 1 of every frame: aim presents just before every {@code divisor}-th refresh once
	 * the display clock is known, or 0 for a plain cap.
	 */
	public void followRefresh(int divisor) {
		refreshDivisor = divisor;
	}

	public boolean isOnRefreshGrid() {
		return onRefreshGrid;
	}

	/**
	 * On the refresh grid a late frame is followed by one at the usual place. The display shows
	 * whole refreshes, so moving the schedule would only move later frames closer to missing one.
	 * Skip places that no longer leave time to render.
	 */
	private void keepGrid(double relNowNs, double periodNs) {
		double needed = Math.min(periodNs * MAX_WORK_FRACTION, Math.max(periodNs * 0.35, nonTickWorkHighNs + 300_000.0));
		double missing = needed - (nextDeadlineNs - relNowNs);
		if (missing > 0.0) nextDeadlineNs += Math.ceil(missing / periodNs) * periodNs;
	}

	/** Frames that keep running late cannot hold the grid. Leave it until they fit again. */
	private void noteLateness(double latenessNs, double periodNs) {
		lateScore = latenessNs > periodNs * 0.1 ? Math.min(64, lateScore + 8) : Math.max(0, lateScore - 1);
		if (lateScore > 32) overloaded = true;
		else if (lateScore == 0) overloaded = false;
	}

	/** Latched Stage 2 present deadline in {@code nanoTime()} ticks for the active frame, or 0 if uncapped/arming. */
	public long latchedTargetPresentNs() {
		return stage2TargetDeadlineNs;
	}

	/**
	 * Unadjusted deadline for Vulkan submission. 0 when
	 * uncapped, arming, re-anchoring after a hitch, without low-latency Stage 1 or sub-ms timer,
	 * or once Stage 2 has run.
	 */
	public long latchedStableSampleNs() {
		return stage1StableSampleNs;
	}

	/** Match camera interpolation during recovery without shifting the GPU deadline. */
	public long mouseSampleNs() {
		return stage1StableSampleNs == 0L ? 0L : interpolationNs;
	}

	/**
	 * Timestamp to sample interpolated game time at for this frame. Anchoring to the latched
	 * Stage 2 {@code targetPresent} makes {@code partialTick} immune to both 20 Hz early wakes and
	 * sudden CPU-work EWMA jumps during high-speed combat/lunges, while evaluating interpolation
	 * near presentation time. Fall back to wall time on implausibly early queries and late wakes.
	 * At high refresh, ease out of the planned sample as lateness grows.
	 */
	public long stableSampleNs(long nowNs) {
		long stable = stage1StableSampleNs;
		int fps = activeFps;
		if (stable <= 0L || fps <= 0) {
			return nowNs;
		}
		long periodNs = 1_000_000_000L / fps;
		long maxLead = periodNs + (periodNs >> 2);
		long lead = stable - nowNs;
		long tolerance = Math.min(STABLE_SAMPLE_LATE_TOLERANCE_NS, periodNs / 8L);
		if (smoothRenderRecovery && lead < -tolerance) {
			// Returning wall time at the cutoff would release both the late
			// tolerance and any unfinished render correction in one jump.
			// Retire one ns of lag per additional ns late. Always start from
			// the frame plan so repeated reads cannot apply recovery twice.
			long lagAtCutoff = stable - plannedInterpolationNs + tolerance;
			long lateBeyondCutoff = -lead - tolerance;
			interpolationNs = nowNs - Math.max(0L, lagAtCutoff - lateBeyondCutoff);
			return interpolationNs;
		}
		if (lead > maxLead || lead < -tolerance) {
			// A late wake has already advanced game time past this deadline. Recover
			// from the sample the camera consumed or the next step will be too short.
			// An implausibly early query still leaves a valid target for this frame.
			interpolationNs = lead < 0L ? nowNs : stable;
			return nowNs;
		}
		return interpolationNs;
	}

	/**
	 * Records post-present completion after {@code GpuSurface.present()} returns (blocking GL
	 * {@code glfwSwapBuffers} or synchronous present paths) so Stage 1 accounts for driver-side
	 * present time and severe present stalls re-anchor cleanly instead of causing short catch-up frames.
	 */
	public void observePostPresent(long postPresentNs, int targetFps) {
		long start = lastPresentStartNs;
		lastPresentStartNs = 0L;
		if (start <= 0L || postPresentNs <= start) {
			return;
		}
		long blockNs = postPresentNs - start;
		long periodNs = targetFps > 0 ? (1_000_000_000L / targetFps) : 16_666_667L;
		double sample = Math.min(blockNs, periodNs * 0.45);
		// Keep the first protective wake after a slow swap. If the driver
		// immediately returns to normal, shed the extra input lead over a few
		// frames. A second slow swap confirms the ordinary slow-decay estimate.
		boolean isolated = smoothPresentRecovery && preSpikePresentNs > 0.0
			&& sample <= preSpikePresentNs + periodNs / 32.0;
		if (presentBlockHighNs <= 0.0) {
			presentBlockHighNs = sample;
		} else if (isolated) {
			double floor = Math.max(sample, preSpikePresentNs);
			presentBlockHighNs = Math.max(floor, presentBlockHighNs - periodNs / 32.0);
			if (presentBlockHighNs == floor) preSpikePresentNs = 0.0;
		} else if (sample > presentBlockHighNs) {
			preSpikePresentNs = smoothPresentRecovery && preSpikePresentNs == 0.0
				&& sample - presentBlockHighNs > periodNs / 5.0 ? presentBlockHighNs : 0.0;
			presentBlockHighNs = presentBlockHighNs * 0.75 + sample * 0.25;
		} else {
			preSpikePresentNs = 0.0;
			presentBlockHighNs = presentBlockHighNs * 0.985 + sample * 0.015;
		}
		if (activeOwner == HookPoint.PRE_PRESENT && activeFps == targetFps && targetFps > 0
			&& originNs != 0L && nextDeadlineNs > 0.0) {
			double periodD = 1_000_000_000.0 / targetFps;
			double relPost = postPresentNs - originNs;
			// Stage 2 already advanced one period and accounted for any late render.
			double late = relPost - (nextDeadlineNs - periodD);
			double threshold = periodD * PRESENT_RECOVERY_START;
			if (late <= threshold) return;
			if (onRefreshGrid && late < MAX_GRID_HITCH_NS) {
				keepGrid(relPost, periodD);
				return;
			}
			if (smoothPresentRecovery && late < periodD) {
				// At high refresh, grow the time available after present returns
				// continuously from 35% to a full period. A hard reset here would turn
				// a tiny delay across the cutoff into a large camera and mouse step.
				nextDeadlineNs += (late - threshold) / (1.0 - PRESENT_RECOVERY_START);
			} else {
				originNs = postPresentNs;
				nextDeadlineNs = periodD;
			}
		}
	}

	/**
	 * Records observed pure CPU work duration (from frame-work start to GPU submit, excluding all
	 * pacer waits), tracked separately for 20 Hz game-tick frames and non-tick frames so Stage 1
	 * wakes early on tick frames and never delays {@code present()}.
	 */
	public void observeCpuWork(long workNs, boolean hadGameTick) {
		if (workNs <= 0L || workNs > 100_000_000L) {
			clearRecentCosts();
			return;
		}
		long periodNs = activeFps > 0 ? (1_000_000_000L / activeFps) : 16_666_667L;
		// Clamp single outlier spikes (e.g. stop-the-world GC pauses) so they cannot blow up
		// predicted Stage 1 work for seconds; tick frames run at 20 Hz (12x slower than 240 FPS),
		// so tick decay uses a faster per-sample factor to match the non-tick wall-clock half-life.
		double sample = Math.min(workNs, Math.max(periodNs * 0.90, 2_500_000.0));
		if (hadGameTick) {
			lastTickTargetNs = stage2TargetDeadlineNs;
			// A second expensive tick confirms the cost even without buffered mouse input.
			tickWorkHighNs = Math.max(estimateTickWork(tickWorkHighNs, sample), Math.min(previousTickCostNs, sample));
			previousTickCostNs = sample;
			// When rendering gets heavier between ticks, the old total can be less
			// than rendering alone. Carry only the extra cost seen on both ticks.
			double renderCost = Math.max(previousRenderCostNs, nonTickWorkHighNs);
			double extra = renderCost > 0.0 ? Math.max(0.0, sample - renderCost) : 0.0;
			confirmedTickExtraNs = Math.min(previousTickExtraNs, extra);
			previousTickExtraNs = extra;
		} else {
			// Two expensive renders in a row need the lead now, before the moving
			// average catches up. Keep the boost separate so a short burst doesn't
			// leave input early for the entire decay of the long-term estimate.
			double cost = Math.min(sample, periodNs * MAX_WORK_FRACTION);
			recentRenderFloorNs = Math.max(Math.min(previousRenderCostNs, cost), recentRenderFloorNs - periodNs / 48.0);
			previousRenderCostNs = cost;
			// Keep the full early wake after a spike. Only unwind it faster if
			// rendering returns to the previous budget within the wake margin.
			if (!smoothRenderRecovery || sample > preSpikeWorkNs + periodNs * 0.08) preSpikeWorkNs = 0.0;
			if (nonTickWorkHighNs <= 0.0) {
				nonTickWorkHighNs = sample;
			} else if (sample > nonTickWorkHighNs) {
				if (smoothRenderRecovery && sample - nonTickWorkHighNs > periodNs / 3.0) {
					// Recurring work needs the normal slow decay, even when several
					// cheap frames separate bursts. Look back three simulation ticks.
					if (lastSpikeTargetNs == 0 || stage1StableSampleNs - lastSpikeTargetNs > 150_000_000L) {
						preSpikeWorkNs = nonTickWorkHighNs;
					}
					lastSpikeTargetNs = stage1StableSampleNs;
				}
				nonTickWorkHighNs = nonTickWorkHighNs * 0.70 + sample * 0.30;
			} else if (preSpikeWorkNs > 0.0) {
				// A large step here would make the next turn longer. Limit the
				// change in input lead while preserving the normal work estimate.
				double floor = Math.max(sample, preSpikeWorkNs);
				nonTickWorkHighNs = Math.max(floor, nonTickWorkHighNs - periodNs / 32.0);
				if (nonTickWorkHighNs == floor) preSpikeWorkNs = 0.0;
			} else {
				nonTickWorkHighNs = nonTickWorkHighNs * 0.985 + sample * 0.015;
			}
		}
	}

	/** Hint from the game thread that the first tick after this nanoTime may need extra work. */
	public void expectHeavyTick(long earliestNs) {
		expectedHeavyTickNs = earliestNs;
	}

	private static double estimateTickWork(double previous, double sample) {
		if (previous <= 0.0) return sample;
		return previous + (sample - previous) * (sample > previous ? 0.22 : 0.10);
	}

	/**
	 * Two-stage predictive low-latency Stage 1 at {@code Minecraft.runTick} HEAD.
	 */
	public long paceTwoStageHead(int targetFps, boolean lowLatency, boolean tickLikely,
								 int configuredSpinTailMicros, boolean captureMode) {
		return paceTwoStageHead(targetFps, lowLatency, tickLikely ? 0L : Long.MAX_VALUE, configuredSpinTailMicros, captureMode);
	}

	/**
	 * Two-stage predictive low-latency Stage 1 at {@code Minecraft.runTick} HEAD using exact time
	 * until the next 20 Hz game tick (assumes sub-ms stable sampling is active).
	 */
	public long paceTwoStageHead(int targetFps, boolean lowLatency, long nsUntilNextTick,
								 int configuredSpinTailMicros, boolean captureMode) {
		return paceTwoStageHead(targetFps, lowLatency, nsUntilNextTick, configuredSpinTailMicros, captureMode, true);
	}

	/**
	 * Two-stage predictive low-latency Stage 1 at {@code Minecraft.runTick} HEAD using exact time
	 * until the next 20 Hz game tick.
	 *
	 * <p>Anchors canonical cadence to {@code GpuSurface.present()} (Stage 2). When
	 * {@code subMsStableSample} is true, latches {@code stage1StableSampleNs = targetPresent} so
	 * {@code advanceGameTime()} samples exact flat present cadence immune to EWMA CPU-work spikes,
	 * and wakes immediately at {@code tickWake} whenever a 20 Hz tick is due on or before
	 * {@code targetPresent}. When false (vanilla millisecond wall clock), keeps the wall-clock
	 * tick-boundary guard so {@code advanceGameTime()} does not wake prematurely before the tick.
	 */
	public long paceTwoStageHead(int targetFps, boolean lowLatency, long nsUntilNextTick,
								 int configuredSpinTailMicros, boolean captureMode, boolean subMsStableSample) {
		return paceTwoStageHead(targetFps, lowLatency, nsUntilNextTick, configuredSpinTailMicros, captureMode,
			subMsStableSample, false);
	}

	/** At high-refresh VSync, ease late renders back onto cadence and limit interpolation jumps. */
	public long paceTwoStageHead(int targetFps, boolean lowLatency, long nsUntilNextTick,
								 int configuredSpinTailMicros, boolean captureMode, boolean subMsStableSample,
								 boolean smoothRecovery) {
		long previous = interpolationNs;
		smoothRenderRecovery = false;
		bufferedInputWakeNs = 0L;
		advancedTickWake = false;
		interpolationNs = 0L;
		stage1StableSampleNs = 0L;
		if (targetFps <= 0) {
			if (activeOwner == HookPoint.PRE_PRESENT || activeOwner == HookPoint.FRAME_HEAD) {
				reset();
			}
			return 0L;
		}
		if (activeOwner != HookPoint.PRE_PRESENT || activeFps != targetFps) {
			clearRecentCosts();
			preSpikeWorkNs = 0.0;
			lastSpikeTargetNs = 0L;
			// A slow cap or a blocking swap in a menu can leave estimates larger than
			// the entire new frame. Relearn those at the new cadence while
			// retaining useful estimates across nearby cap changes.
			long period = 1_000_000_000L / targetFps;
			if (nonTickWorkHighNs >= period) nonTickWorkHighNs = 0.0;
			if (tickWorkHighNs >= period) tickWorkHighNs = 0.0;
			if (bufferedTickNs >= period || previousTickWorkNs >= period) {
				bufferedTickNs = previousTickWorkNs = 0L;
			}
			presentBlockHighNs = 0.0;
			// An active two-stage schedule already knows when the previous frame was due.
			// Replace just its next period. Starting over would present one frame immediately
			// with no mouse deadline and leave interpolation on wall time for that frame.
			boolean retime = activeOwner == HookPoint.PRE_PRESENT && activeFps > 0
				&& originNs != 0L && nextDeadlineNs != 0.0 && stage2TargetDeadlineNs == 0L;
			if (retime) {
				nextDeadlineNs += 1e9 / targetFps - 1e9 / activeFps;
				previous = 0L;
			} else {
				originNs = 0L;
				nextDeadlineNs = 0.0;
				stage2TargetDeadlineNs = 0L;
			}
			activeOwner = HookPoint.PRE_PRESENT;
			activeFps = targetFps;
		}
		boolean wasOnRefreshGrid = onRefreshGrid;
		onRefreshGrid = refreshDivisor > 0 && lowLatency && smoothRecovery && subMsStableSample && !captureMode
			&& !overloaded && refreshLock.ready();
		if (onRefreshGrid && !wasOnRefreshGrid) refreshLock.beginApproach();
		if (originNs == 0L || nextDeadlineNs == 0.0) {
			stage2TargetDeadlineNs = 0L;
			return 0L;
		}
		long nowNs = ops.nanoTime();
		double periodNs = 1_000_000_000.0 / targetFps;
		double relNowNs = nowNs - originNs;
		if (onRefreshGrid) {
			nextDeadlineNs += refreshLock.stepNs(originNs + Math.round(nextDeadlineNs), periodNs, refreshDivisor);
			double late = relNowNs - nextDeadlineNs;
			if (late > periodNs * 0.75 && late < MAX_GRID_HITCH_NS) {
				clearRecentCosts();
				keepGrid(relNowNs, periodNs);
			}
		}
		if (relNowNs > nextDeadlineNs + periodNs * 0.75) {
			// Genuine hitch before frame start: let Stage 2 re-anchor cleanly at present time.
			clearRecentCosts();
			originNs = 0L;
			nextDeadlineNs = 0.0;
			stage2TargetDeadlineNs = 0L;
			return 0L;
		}
		long targetPresent = originNs + Math.round(nextDeadlineNs);
		stage2TargetDeadlineNs = targetPresent;
		if (!lowLatency) {
			return 0L;
		}
		double nonTickBase = nonTickWorkHighNs > 0.0 ? nonTickWorkHighNs : Math.min(1_200_000.0, periodNs * 0.35);
		nonTickBase = Math.max(nonTickBase, recentRenderFloorNs);
		if (lastTickTargetNs != 0L && targetPresent - lastTickTargetNs > 150_000_000L) clearRecentTicks();
		// A recent render spike can raise the non-tick estimate above the entire
		// tick frame estimate. The simulation still has to run before reading input.
		boolean highRefreshSync = smoothRecovery && subMsStableSample && !captureMode && targetFps >= 120;
		smoothRenderRecovery = highRefreshSync;
		// Forget the estimate after three missing 20 Hz ticks (pause, menus, focus loss).
		if (!highRefreshSync || targetPresent - bufferedTickTargetNs > 150_000_000L) {
			bufferedTickNs = 0L;
			previousTickWorkNs = 0L;
		}
		// Prefer measured simulation time when the backend can defer input.
		double tickExtra = bufferedTickNs > 0L ? bufferedTickNs : confirmedTickExtraNs;
		double tickBase = Math.max(tickWorkHighNs, nonTickBase + tickExtra);
		// Include observed driver present-block latency (e.g. GL glfwSwapBuffers) capped to 25% of period
		// so blocking swaps do not eat into Stage 2 slack on the following frame.
		long presentPadNs = Math.min(Math.round(periodNs * 0.25), Math.round(presentBlockHighNs * 0.5));
		long marginNs = captureMode
			? 150_000L
			: Math.min(350_000L, Math.max(150_000L, Math.round(periodNs * 0.08)));
		long maxPredictedNs = Math.round(periodNs * MAX_WORK_FRACTION);
		long normalPredictedNs = Math.min(maxPredictedNs, Math.round(nonTickBase) + presentPadNs + marginNs);
		long tickPredictedNs = Math.min(maxPredictedNs, Math.round(tickBase) + presentPadNs + marginNs);

		long normalWake = targetPresent - normalPredictedNs;
		bufferedInputWakeNs = highRefreshSync ? normalWake : 0L;
		long tickWake = targetPresent - tickPredictedNs;
		stage1StableSampleNs = subMsStableSample ? targetPresent : 0L;
		interpolationNs = stage1StableSampleNs;
		if (highRefreshSync && previous != 0L) {
			interpolationNs = recoverInterpolation(previous, interpolationTargetNs, targetPresent, Math.round(periodNs));
		}
		plannedInterpolationNs = interpolationNs;
		interpolationTargetNs = targetPresent;
		boolean tickDue = nsUntilNextTick <= 0L;
		long stage1Deadline = normalWake;
		if (!tickDue && nsUntilNextTick != Long.MAX_VALUE) {
			long tickDueNs = nowNs + nsUntilNextTick;
			if (subMsStableSample) {
				// Predict from the same clock that advanceGameTime() will consume.
				tickDue = tickDueNs <= interpolationNs + STABLE_TICK_TRIGGER_GUARD_NS;
			} else {
				// Vanilla wall-clock fallback: only wake early if due by normalWake (+1 ms for
				// Util.getMillis() quantization), and never before tickDueNs + 0.5 ms.
				if (tickDueNs <= normalWake + 1_000_000L) {
					stage1Deadline = Math.min(normalWake, Math.max(tickDueNs + 500_000L, tickWake));
				}
			}
		}
		if (tickDue) {
			stage1Deadline = tickWake;
			if (expectedHeavyTickNs != 0L && tickWake >= expectedHeavyTickNs) {
				long earliest = expectedHeavyTickNs;
				expectedHeavyTickNs = 0L;
				// A forecast expires after one 20 Hz tick plus a scheduling margin.
				// Never pull the tick ahead of the event that makes the work due.
				if (highRefreshSync && tickWake - earliest <= 75_000_000L
						&& configuredSpinTailMicros > 0 && ops.preciseWakeSource()) {
					stage1Deadline = Math.max(earliest, Math.max(tickWake - 2_000_000L, targetPresent - maxPredictedNs));
					advancedTickWake = stage1Deadline < tickWake;
				}
			}
		}
		if (stage1Deadline <= nowNs) {
			return 0L;
		}
		return waitForInput(stage1Deadline, configuredSpinTailMicros, captureMode, Math.round(periodNs));
	}

	/**
	 * A late submit shifts the presentation schedule after this frame's camera has already been
	 * sampled. Applying the entire shift on the next frame makes steady motion jump. Repay small
	 * shifts at 5% of a period per frame. Never hold more than a third of a period or 1.5 ms.
	 * A single missed refresh can leave the next image on screen for only a normal
	 * period. Keep the same bound there and taper it away for longer stalls.
	 */
	private static long recoverInterpolation(long previous, long previousTarget, long target, long period) {
		long shift = target - previous - period;
		long allowance = period / 20;
		if (shift <= allowance) return target;
		// A gap of two periods includes the normal frame plus one missed refresh.
		// Taper continuously beyond it. Carry any previous correction without
		// adding it to an already long step.
		long gap = target - previousTarget;
		long carried = Math.max(0L, previousTarget - previous);
		long limit = Math.min(period / 3, 1_500_000L);
		long available = Math.max(carried, 2 * period + period / 2 - gap);
		return target - Math.min(shift - allowance, Math.min(limit, available));
	}

	/**
	 * Two-stage Stage 2 immediately AFTER {@code CommandEncoder.submit()} and BEFORE
	 * {@code GpuSurface.present()}. Aligns present calls to exact nanosecond cadence across both
	 * normal and 20 Hz tick frames while overlapping GPU command execution during the residual wait.
	 *
	 * @return {@code true} if Ephemera handled this frame's pacing
	 */
	public boolean paceTwoStagePrePresent(int targetFps, int configuredSpinTailMicros, boolean captureMode) {
		return paceTwoStagePrePresent(targetFps, configuredSpinTailMicros, captureMode, 0);
	}

	/** Below refresh, only the difference between the cap period and a refresh is spare time. */
	public boolean paceTwoStagePrePresent(int targetFps, int configuredSpinTailMicros, boolean captureMode, int refreshHz) {
		boolean syncRecovery = smoothRenderRecovery && !captureMode;
		smoothRenderRecovery = false;
		stage1StableSampleNs = 0L;
		if (targetFps <= 0) {
			if (activeOwner == HookPoint.PRE_PRESENT) {
				reset();
			}
			return false;
		}
		long nowNs = ops.nanoTime();
		double periodNs = 1_000_000_000.0 / targetFps;
		// Even the first present after arming or a hitch can block. Use this timestamp
		// for every immediate return and replace it after a scheduled wait below.
		lastPresentStartNs = nowNs;
		smoothPresentRecovery = false;
		if (activeOwner != HookPoint.PRE_PRESENT || activeFps != targetFps || originNs == 0L || nextDeadlineNs == 0.0) {
			activeOwner = HookPoint.PRE_PRESENT;
			activeFps = targetFps;
			restartAt(nowNs, periodNs);
			stage2TargetDeadlineNs = 0L;
			return true;
		}
		long target = stage2TargetDeadlineNs != 0L ? stage2TargetDeadlineNs : (originNs + Math.round(nextDeadlineNs));
		stage2TargetDeadlineNs = 0L;
		double relNowNs = nowNs - originNs;
		noteLateness(relNowNs - nextDeadlineNs, periodNs);
		if (onRefreshGrid && nowNs > target && relNowNs - nextDeadlineNs < MAX_GRID_HITCH_NS) {
			smoothPresentRecovery = relNowNs - nextDeadlineNs < periodNs;
			nextDeadlineNs += periodNs;
			keepGrid(relNowNs, periodNs);
			return true;
		}
		if (relNowNs > nextDeadlineNs + periodNs * (syncRecovery ? 1.0 : 0.75)) {
			// Genuine hitch during tick/render: re-anchor cleanly at present without burst catch-up.
			restartAt(nowNs, periodNs);
			return true;
		}
		smoothPresentRecovery = syncRecovery;
		// A short catch-up frame at a VRR cap can hit the display ceiling, queueing the next
		// image. Apply the same limit whether rendering ran long or the final wait woke late.
		double maxCatchUp = refreshHz > targetFps
			? periodNs - 1_000_000_000.0 / refreshHz : Double.POSITIVE_INFINITY;
		if (nowNs > target) {
			double lateness = relNowNs - nextDeadlineNs;
			// At high refresh, taper through the last fifth of a period.
			// Cutting off earlier amplifies a partial miss in the next camera sample.
			// Leave at least 90% of a frame for the following submit.
			double shift = syncRecovery
				? lateness - Math.min(Math.min(maxCatchUp, lateness * 0.15),
					Math.min(periodNs * 0.10, (periodNs - lateness) * 0.5))
				: phaseShift(lateness, periodNs, Math.min(maxCatchUp, lateness * 0.15));
			nextDeadlineNs += periodNs + shift;
			return true;
		}
		waitUntil(target, configuredSpinTailMicros, captureMode, Math.round(periodNs), !captureMode);
		long afterWaitNs = ops.nanoTime();
		lastPresentStartNs = afterWaitNs;
		nextDeadlineNs += periodNs;
		correctWake(target, afterWaitNs, periodNs, maxCatchUp);
		return true;
	}

	/** A new schedule can start on the grid: the display quantizes this first interval anyway. */
	private void restartAt(long nowNs, double periodNs) {
		originNs = nowNs;
		nextDeadlineNs = periodNs;
		if (onRefreshGrid) {
			refreshLock.beginApproach();
			nextDeadlineNs += refreshLock.errorNs(nowNs + Math.round(periodNs));
			keepGrid(0.0, periodNs);
		}
	}

	/** The next period has already been scheduled. An interrupted wait must not bank idle time. */
	private void correctWake(long target, long afterWaitNs, double periodNs, double maxCatchUp) {
		long wakeOvershoot = afterWaitNs - target;
		if (onRefreshGrid && wakeOvershoot >= 0L && wakeOvershoot < MAX_GRID_HITCH_NS) {
			if (wakeOvershoot >= periodNs * 0.75) smoothPresentRecovery = false;
			keepGrid(afterWaitNs - originNs, periodNs);
		} else if (wakeOvershoot < 0L || wakeOvershoot >= periodNs * 0.75) {
			smoothPresentRecovery = false;
			restartAt(afterWaitNs, periodNs);
		} else if (wakeOvershoot > Math.min(maxCatchUp, Math.min(200_000.0, periodNs * 0.2))) {
			// Keep ordinary wake jitter on the original schedule. Above that margin,
			// ease into half recovery without a 100 us jump at the boundary.
			double catchUp = Math.min(maxCatchUp, Math.max(200_000.0, wakeOvershoot * 0.5));
			nextDeadlineNs += phaseShift(wakeOvershoot, periodNs, catchUp);
		}
	}

	// Limit how much a late frame can shorten its successor. Taper catch-up to
	// zero at the same 3/4-period boundary where a hitch resets the schedule.
	private static double phaseShift(double late, double period, double catchUp) {
		return late - Math.min(catchUp, Math.min(period * 0.2, period * 0.75 - late));
	}

	/**
	 * Early CPU finishes can move GPU completion (and hence scanout) even when present calls
	 * are perfectly spaced. Spend part of the existing wait before the final Vulkan submit.
	 * Leave the last 450 us for GPU overlap, inside the final spin reserve so present won't
	 * park a second time. Only present consumes the deadline and signals the worker.
	 */
	public long paceVulkanSubmit(int configuredSpinTailMicros, boolean captureMode) {
		return paceVulkanSubmit(configuredSpinTailMicros, captureMode, 0L);
	}

	/**
	 * GPU-time-aware variant of {@link #paceVulkanSubmit(int, boolean)}: widens the pre-submit lead
	 * to at least {@code requiredGpuLeadNs} (or skips holding submit altogether when GPU execution
	 * exceeds one-fifth of the frame period, such as 1440p GUI menu blur at 240 Hz) so heavy frames
	 * never starve GPU overlap and miss VBlank.
	 */
	public long paceVulkanSubmit(int configuredSpinTailMicros, boolean captureMode, long requiredGpuLeadNs) {
		long target = stage1StableSampleNs;
		if (target == 0L || captureMode || configuredSpinTailMicros < VULKAN_SUBMIT_LEAD_US
				|| !ops.preciseWakeSource() || ops.isInterrupted()) {
			return 0L;
		}
		long periodNs = 1_000_000_000L / activeFps;
		long leadNs = Math.max(VULKAN_SUBMIT_LEAD_US * 1_000L, requiredGpuLeadNs);
		if (periodNs > HIGH_REFRESH_PERIOD_NS || periodNs / 5L < leadNs) {
			return 0L;
		}
		// Apply the same one-fifth-period cap as effectiveReserveNs before
		// splitting the budget. Otherwise a large setting can spin through the
		// entire cap here and again for the remaining lead before present.
		// waitUntil still protects the submit with its adaptive wake margin.
		int spinBudgetUs = Math.min(configuredSpinTailMicros, (int) (periodNs / 5_000L));
		int leadUs = (int) ((leadNs + 999L) / 1_000L);
		return waitUntil(target - leadNs, Math.max(0, spinBudgetUs - leadUs), false, periodNs, false);
	}

	/** Only a stable, high-refresh, low-latency frame has a late input deadline. */
	public boolean hasBufferedInputDeadline() {
		return bufferedInputWakeNs != 0L && stage1StableSampleNs != 0L;
	}

	/** Measure simulation before surface acquisition and rendering. A quick tick can
	 * finish before a normal frame would start. Spend only that spare lead here. */
	public long paceBufferedTick(long frameWorkStartNs, int configuredSpinTailMicros) {
		if (!hasBufferedInputDeadline() || configuredSpinTailMicros <= 0
				|| !ops.preciseWakeSource() || ops.isInterrupted()) return 0L;
		long now = ops.nanoTime();
		long periodNs = 1_000_000_000L / activeFps;
		long workNs = now - frameWorkStartNs;
		long wake = bufferedInputWakeNs;
		bufferedInputWakeNs = 0L;
		if (workNs <= 0L) {
			previousTickWorkNs = 0L;
			return 0L;
		}
		// A simulation that missed its refresh still predicts the next tick. Bound
		// its contribution to the maximum lead Stage 1 can actually schedule.
		long sample = Math.min(workNs, Math.round(periodNs * MAX_WORK_FRACTION));
		// Match the full tick estimate's decay. Only the unused simulation budget
		// can fund a longer park. Expensive rendering also raises tickWorkHighNs.
		long spareNs = bufferedTickNs - workNs;
		bufferedTickNs = bufferedTickNs == 0L ? Math.min(sample, 1_000_000L)
			: Math.round(estimateTickWork(bufferedTickNs, sample));
		// Two consecutive expensive simulations justify waking earlier on the
		// next tick. The smaller cost keeps a single stall out of this fast path.
		bufferedTickNs = Math.max(bufferedTickNs, Math.min(previousTickWorkNs, sample));
		previousTickWorkNs = sample;
		bufferedTickTargetNs = stage1StableSampleNs;
		if (now >= wake) return 0L;
		long limit = inputSpinBudget(periodNs, configuredSpinTailMicros);
		// A forecast can be cheap or cancelled. Return unused time to the existing
		// input wait instead of reading the mouse up to two milliseconds early.
		if (advancedTickWake && wake - now > limit) {
			return waitForInput(wake, configuredSpinTailMicros, false, periodNs);
		}
		if (spareNs > limit && wake - now > limit && limit == inputTailLimit(periodNs)
				&& overshootEstimateNs < limit) {
			return waitForInput(Math.min(wake, now + spareNs), configuredSpinTailMicros, false, periodNs);
		}
		return waitUntil(Math.min(wake, now + limit), configuredSpinTailMicros, false, periodNs);
	}

	public double predictedTickWorkMs() {
		return tickWorkHighNs / 1_000_000.0;
	}

	/** Both checks measure work since the frame started after any input wait. */
	public static boolean inputPollDue(long elapsedNs) {
		return elapsedNs >= 500_000L;
	}

	public boolean shouldRefreshMouseInput(boolean hadGameTick, long frameWorkStartNs) {
		return hadGameTick && frameWorkStartNs != 0L && inputPollDue(ops.nanoTime() - frameWorkStartNs);
	}

	/**
	 * Runs at frame head ({@code Minecraft.runTick} HEAD). When {@code lowLatency} is enabled and
	 * {@code targetFps} is active ({@code 1..999}), paces here before input/tick/render.
	 *
	 * @return nanoseconds spent waiting (0 if arming, late, or inactive)
	 */
	public long paceFrameHead(int targetFps, boolean lowLatency, int configuredSpinTailMicros) {
		return paceFrameHead(targetFps, lowLatency, configuredSpinTailMicros, false);
	}

	/**
	 * Runs at frame head ({@code Minecraft.runTick} HEAD). When {@code lowLatency} is enabled and
	 * {@code targetFps} is active ({@code 1..999}), paces here before input/tick/render.
	 *
	 * @param captureMode when true, enforces {@code configuredSpinTailMicros} as an upper bound on
	 *                    the busy-spin reserve so idle frame time parks and yields CPU to encoders
	 * @return nanoseconds spent waiting (0 if arming, late, or inactive)
	 */
	public long paceFrameHead(int targetFps, boolean lowLatency, int configuredSpinTailMicros, boolean captureMode) {
		stage1StableSampleNs = 0L;
		if (targetFps <= 0 || !lowLatency) {
			if (activeOwner == HookPoint.FRAME_HEAD || activeOwner == HookPoint.PRE_PRESENT) {
				reset();
			}
			return 0L;
		}
		return paceFallback(HookPoint.FRAME_HEAD, targetFps, configuredSpinTailMicros, captureMode);
	}

	/**
	 * Runs at post-swap ({@code FramerateLimiter.limitDisplayFPS}).
	 *
	 * @return {@code true} if Ephemera handled (or already handled at frame-head) this frame's wait
	 *         so vanilla's {@code FramerateLimiter} should be cancelled
	 */
	public boolean pacePostSwap(int targetFps, int configuredSpinTailMicros) {
		return pacePostSwap(targetFps, configuredSpinTailMicros, false);
	}

	public boolean pacePostSwap(int targetFps, int configuredSpinTailMicros, boolean captureMode) {
		if (activeOwner == HookPoint.FRAME_HEAD || activeOwner == HookPoint.PRE_PRESENT) {
			if (targetFps > 0 && activeFps <= targetFps) {
				// Frame-head or pre-present owns this frame's cadence even when it only armed or
				// re-anchored after a hitch; letting vanilla sleep here would double-wait.
				return true;
			}
			// A tighter native restriction appeared mid-frame (e.g. minimized); let it take effect.
			reset();
			return false;
		}
		if (targetFps <= 0) {
			reset();
			return false;
		}
		paceFallback(HookPoint.POST_SWAP, targetFps, configuredSpinTailMicros, captureMode);
		return true;
	}

	private long paceFallback(HookPoint owner, int fps, int spinMicros, boolean captureMode) {
		long now = ops.nanoTime();
		long deadline = advanceDeadline(owner, fps, now);
		// A late arrival was already handled by advanceDeadline.
		if (deadline == 0L || deadline <= now) return 0L;
		double period = 1e9 / fps;
		long waited = waitUntil(deadline, spinMicros, captureMode, Math.round(period));
		correctWake(deadline, ops.nanoTime(), period, Double.POSITIVE_INFINITY);
		return waited;
	}

	/**
	 * Computes the next deadline in nanoseconds, returning {@code 0L} when arming or re-anchoring
	 * after a hitch ({@code > 0.75 * period}).
	 */
	long advanceDeadline(HookPoint owner, int fps, long nowNs) {
		double periodNs = 1_000_000_000.0 / fps;
		if (owner != activeOwner || fps != activeFps) {
			activeOwner = owner;
			activeFps = fps;
			originNs = nowNs;
			nextDeadlineNs = periodNs;
			return 0L;
		}
		double relNowNs = nowNs - originNs;
		if (nextDeadlineNs == 0.0 || relNowNs > nextDeadlineNs + periodNs * 0.75) {
			// First frame or genuine hitch: re-anchor cleanly without burst catch-up.
			originNs = nowNs;
			nextDeadlineNs = periodNs;
			return 0L;
		}
		long target = originNs + Math.round(nextDeadlineNs);
		if (nowNs > target) {
			// Mildly late frame (0 < lateness <= 0.75 * period): damp phase smoothly to prevent
			// long-short sawtooth oscillation while keeping average framerate steady.
			double lateness = relNowNs - nextDeadlineNs;
			nextDeadlineNs += periodNs + phaseShift(lateness, periodNs, lateness * 0.5);
		} else {
			nextDeadlineNs += periodNs;
		}
		return target;
	}

	/**
	 * Waits until {@code deadlineNs} using adaptive park + bounded re-park + precision spin tail.
	 */
	public long waitUntil(long deadlineNs, int configuredSpinTailMicros) {
		return waitUntil(deadlineNs, configuredSpinTailMicros, false);
	}

	/**
	 * Waits until {@code deadlineNs} using adaptive park + bounded re-park + precision spin tail.
	 * In {@code captureMode}, the reserve is capped at {@code configuredSpinTailMicros} so OS wake
	 * overshoot spikes never expand busy-spinning at the expense of capture encoders.
	 */
	public long waitUntil(long deadlineNs, int configuredSpinTailMicros, boolean captureMode) {
		return waitUntil(deadlineNs, configuredSpinTailMicros, captureMode, 0L);
	}

	long waitUntil(long deadlineNs, int configuredSpinTailMicros, boolean captureMode, long periodNs) {
		return waitUntil(deadlineNs, configuredSpinTailMicros, captureMode, periodNs, false);
	}

	long waitUntil(long deadlineNs, int configuredSpinTailMicros, boolean captureMode, long periodNs,
				   boolean notifyBeforeSpinTail) {
		long startNs = ops.nanoTime();
		if (deadlineNs - startNs <= 0L) {
			return 0L;
		}
		long now = parkPhase(startNs, deadlineNs, configuredSpinTailMicros, captureMode, periodNs, false);
		if (notifyBeforeSpinTail) {
			// A large OS wake reserve protects this thread. The presenter only
			// needs enough time to unpark near submission, even after a stall.
			while (deadlineNs - now > PRESENT_WORKER_LEAD_NS) {
				ops.onSpinWait();
				now = ops.nanoTime();
			}
			if (now < deadlineNs) {
				ops.beforeSpinTail(deadlineNs);
				now = ops.nanoTime();
			}
		}
		while (now < deadlineNs) {
			ops.onSpinWait();
			now = ops.nanoTime();
		}

		return Math.max(0L, now - startNs);
	}

	/**
	 * Stage 1. If a high-resolution park returns slightly early at high refresh, finish
	 * the wait before polling input. Otherwise an even present cadence can still sample
	 * unequal amounts of mouse travel. Never spin through a spurious early wake, a
	 * capture frame, or a frame too busy to park. Only Stage 2 signals the present worker.
	 */
	long waitForInput(long deadlineNs, int configuredSpinTailMicros, boolean captureMode, long periodNs) {
		long startNs = ops.nanoTime();
		if (deadlineNs - startNs <= 0L) {
			return 0L;
		}
		long now = parkPhase(startNs, deadlineNs, configuredSpinTailMicros, captureMode, periodNs, true);
		if (now > startNs && now < deadlineNs && !captureMode && periodNs <= HIGH_REFRESH_PERIOD_NS
				&& ops.preciseWakeSource() && !ops.isInterrupted()) {
			long limit = inputSpinBudget(periodNs, configuredSpinTailMicros);
			if (deadlineNs - now <= limit) {
				while (now < deadlineNs) {
					ops.onSpinWait();
					now = ops.nanoTime();
				}
			}
		}
		return Math.max(0L, now - startNs);
	}

	private static long inputTailLimit(long periodNs) {
		return Math.min(periodNs / 8, MAX_INPUT_TAIL_NS);
	}

	private static long inputSpinBudget(long periodNs, int configuredSpinTailMicros) {
		return Math.min(inputTailLimit(periodNs), Math.max(0, configuredSpinTailMicros) * 1_000L);
	}

	/**
	 * Adaptive park with bounded retries. Input and presentation have separate wake margins.
	 */
	private long parkPhase(long startNs, long deadlineNs, int configuredSpinTailMicros, boolean captureMode,
						   long periodNs, boolean inputWait) {
		long remaining = deadlineNs - startNs;
		long minReserve = captureMode ? CAPTURE_MIN_RESERVE_NS : MIN_RESERVE_NS;
		long baseSpinNs = Math.max(minReserve, configuredSpinTailMicros * 1_000L);
		// waitForInput can only finish a wake inside the configured spin budget.
		// A larger adaptive present reserve would turn clean wakes into early mouse polls.
		boolean preciseInput = inputWait && !captureMode && periodNs <= HIGH_REFRESH_PERIOD_NS && ops.preciseWakeSource();
		long reserveNs = preciseInput
			? inputSpinBudget(periodNs, configuredSpinTailMicros)
			: parkReserveNs(baseSpinNs, captureMode, periodNs, inputWait);
		long reparkMargin = captureMode ? CAPTURE_REPARK_EXTRA_MARGIN_NS : REPARK_EXTRA_MARGIN_NS;

		int parks = 0;
		long now = startNs;
		while (remaining > reserveNs && parks <= MAX_REPARK_RETRIES) {
			if ((inputWait && ops.isInterrupted()) || (parks > 0 && remaining <= reserveNs + reparkMargin)) {
				break;
			}
			long parkRequest = remaining - reserveNs;
			if (parkRequest <= 0L) {
				break;
			}
			long beforePark = now;
			ops.parkNanos(parkRequest);
			now = ops.nanoTime();
			long actualPark = now - beforePark;
			observeParkOvershoot(parkRequest, actualPark);
			parks++;
			remaining = deadlineNs - now;
			if (!preciseInput) reserveNs = parkReserveNs(baseSpinNs, captureMode, periodNs, inputWait);
		}
		return now;
	}

	private long parkReserveNs(long baseSpinNs, boolean captureMode, long periodNs, boolean inputWait) {
		long reserveNs = effectiveReserveNs(baseSpinNs, captureMode, periodNs);
		if (!inputWait) {
			return reserveNs;
		}
		return Math.min(reserveNs, Math.max(CAPTURE_MIN_RESERVE_NS, Math.round(overshootEstimateNs)));
	}

	/**
	 * Fast-attack / slow-decay overshoot estimator:
	 * Larger overshoots raise the estimate by 40% of the difference. Smaller ones
	 * reduce it by 6%, including exact wakes. Task permits that end a park
	 * early say nothing about timer accuracy.
	 */
	public void observeParkOvershoot(long requestedNanos, long actualNanos) {
		if (requestedNanos <= 0L || actualNanos < requestedNanos) {
			return;
		}
		long overshoot = actualNanos - requestedNanos;
		// Precise wake sources (Win32 hi-res waitable timer) still carry ~150-300 us Windows
		// kernel timer quantum jitter, so keep a realistic 150 us floor while still staying well
		// below the conservative LockSupport floor.
		double floorNs = ops.preciseWakeSource() ? 150_000.0 : 200_000.0;
		long clamped = Math.min(overshoot, MAX_RESERVE_NS);
		overshootEstimateNs += (clamped - overshootEstimateNs) * (clamped > overshootEstimateNs ? 0.40 : 0.06);
		overshootEstimateNs = Math.max(floorNs, overshootEstimateNs);
	}

	public long effectiveReserveNs(long baseSpinNs) {
		return effectiveReserveNs(baseSpinNs, false);
	}

	public long effectiveReserveNs(long baseSpinNs, boolean captureMode) {
		return effectiveReserveNs(baseSpinNs, captureMode, 0L);
	}

	/**
	 * Computes the spin reserve, bounded cleanly against {@code periodNs} when active so high-FPS
	 * caps (300–1000 FPS, where {@code periodNs} is 1.0–3.33 ms) never lock into 100% busy-spinning
	 * after a transient OS preemption spike.
	 */
	public long effectiveReserveNs(long baseSpinNs, boolean captureMode, long periodNs) {
		if (captureMode) {
			long res = Math.min(MAX_RESERVE_NS, Math.max(CAPTURE_MIN_RESERVE_NS, baseSpinNs));
			return periodNs > 0L ? Math.min(res, Math.max(CAPTURE_MIN_RESERVE_NS, (periodNs * 2L) / 5L)) : res;
		}
		// Precise wake sources need a much smaller safety pad; also clamp the user-configured spin
		// tail to a sane fraction of the frame period so a large setting cannot inflate the reserve
		// beyond what the adaptive estimate actually requires at high FPS caps.
		boolean precise = ops.preciseWakeSource();
		long padNs = precise ? 125_000L : 180_000L;
		long adaptive = Math.round(overshootEstimateNs * 1.25) + padNs;
		long spinNs = periodNs > 0L ? Math.min(baseSpinNs, periodNs / 5L) : baseSpinNs;
		long chosen = Math.max(spinNs, adaptive);
		long maxForPeriod = periodNs > 0L
			? Math.min(MAX_RESERVE_NS, Math.max(MIN_RESERVE_NS, (periodNs * 3L) / 5L))
			: MAX_RESERVE_NS;
		return Math.min(maxForPeriod, Math.max(MIN_RESERVE_NS, chosen));
	}

	public int adaptiveOvershootMicros() {
		return (int) Math.round(overshootEstimateNs / 1_000.0);
	}

	public HookPoint activeOwner() {
		return activeOwner;
	}
}
