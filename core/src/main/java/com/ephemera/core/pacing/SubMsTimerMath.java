package com.ephemera.core.pacing;

/**
 * Pure-Java sub-millisecond clock helper for {@code DeltaTracker.Timer}.
 *
 * <p>Vanilla Minecraft advances its render interpolation clock with integer milliseconds
 * ({@code Util.getMillis()}). Above 1,000 FPS (&lt;1.0 ms/frame), roughly half of all frames see
 * {@code currentMs - lastMs == 0}, freezing {@code partialTick} for a frame before jumping a full
 * millisecond on the next frame. Tracking monotonic nanoseconds eliminates that staircase while
 * automatically falling back to caller-supplied millisecond deltas whenever a synthetic clock
 * (replay mods, tick warp, or debugger pauses) diverges from wall time.
 */
public final class SubMsTimerMath {
	/** Maximum allowed divergence between integer-ms arg delta and nanosecond wall delta. */
	public static final long WALL_CLOCK_TOLERANCE_MS = 2L;
	/** Maximum single-step elapsed time accepted as monotonic sub-ms wall time (5 seconds). */
	private static final long MAX_WALL_STEP_NS = 5_000_000_000L;
	/** Float residual drift threshold before resyncing double residual to external state (e.g. unPause). */
	private static final float RESIDUAL_RESYNC_EPSILON = 1.0e-5f;

	private SubMsTimerMath() {}

	/**
	 * Elapsed work since a 20 Hz tick's clock sample. Only advance the visual
	 * interpolation within the known pair of poses. A smaller time cap would
	 * push movement from a slow tick into the next, often very short, frame.
	 */
	public static long tickRenderOffsetNs(float residual, long elapsedNs) {
		return tickRenderOffsetNs(residual, elapsedNs, 0L);
	}

	/** Track the last two ordinary delays. A single slow acquisition must not mask
	 * the following tick's work. Never feed simulation work into the baseline. */
	public static final class RenderDelay {
		private long recent, older, baseline;

		public void reset() {
			recent = older = baseline = 0;
		}

		public long offsetNs(float residual, long delayNs, boolean tick) {
			long shared = older == 0 ? recent : Math.min(recent, older);
			// Removing all of a new shared wait on the third frame would
			// shorten that camera step by the entire increase. Retire at most
			// 5% of the shared wait per frame. A shorter wait takes effect now.
			baseline = baseline == 0 ? shared : Math.min(shared, baseline + Math.max(1, shared / 20));
			older = tick ? 0 : recent;
			recent = tick ? baseline : Math.max(0, delayNs);
			if (!tick && baseline == 0) return 0;
			return tickRenderOffsetNs(residual, delayNs, baseline);
		}
	}

	/** Only the extra time relative to ordinary frames belongs to this render.
	 * A recurring wait for the next swapchain image is already in the frame cadence. */
	public static long tickRenderOffsetNs(float residual, long elapsedNs, long previousDelayNs) {
		long baselineNs = Math.max(0L, previousDelayNs);
		if (elapsedNs <= baselineNs || !(residual >= 0 && residual < 1)) return 0;
		long remainingNs = (long) ((1.0 - residual) * 50_000_000.0);
		return Math.min(remainingNs, elapsedNs - baselineNs);
	}

	/**
	 * Resolves elapsed milliseconds with nanosecond resolution when {@code currentMs - lastMs}
	 * agrees with monotonic {@code nowNs - lastNs}, otherwise falls back to exact integer
	 * {@code (double)(currentMs - lastMs)} so synthetic clocks work identically to vanilla.
	 */
	public static double resolveElapsedMs(long currentMs, long lastMs, long nowNs, long lastNs, boolean initialized) {
		if (!initialized || !wallClockAgrees(currentMs, lastMs, nowNs, lastNs)) {
			return (double) (currentMs - lastMs);
		}
		return (nowNs - lastNs) * 1.0e-6;
	}

	/**
	 * Like {@link #resolveElapsedMs} but measures elapsed time between game-time sample points
	 * ({@code sampleNs}) that may sit slightly ahead of wall time, such as the frame pacer's
	 * stable two-stage sample. Synthetic-clock detection still compares the caller's ms delta
	 * against real wall time ({@code wallNs}), so a shifted sample never trips the fallback.
	 */
	public static double resolveSampledElapsedMs(long currentMs, long lastMs, long wallNs, long lastWallNs,
												 long sampleNs, long lastSampleNs, boolean initialized) {
		if (!initialized || !wallClockAgrees(currentMs, lastMs, wallNs, lastWallNs)) {
			return (double) (currentMs - lastMs);
		}
		return Math.max(0L, sampleNs - lastSampleNs) * 1.0e-6;
	}

	/**
	 * Game-time sample timestamp for this frame: {@code candidateNs} (wall time or the pacer's
	 * stable sample), never earlier than the previous sample so game time cannot run backwards
	 * when switching between capped and uncapped pacing.
	 */
	public static long monotonicSampleNs(long candidateNs, long lastSampleNs, boolean initialized) {
		return initialized ? Math.max(lastSampleNs, candidateNs) : candidateNs;
	}

	public static boolean wallClockAgrees(long currentMs, long lastMs, long nowNs, long lastNs) {
		long nsDelta = nowNs - lastNs;
		if (nsDelta < 0L || nsDelta > MAX_WALL_STEP_NS) {
			return false;
		}
		long wallDeltaMs = nsDelta / 1_000_000L;
		return Math.abs((currentMs - lastMs) - wallDeltaMs) <= WALL_CLOCK_TOLERANCE_MS;
	}

	/**
	 * Keeps a double-precision tick residual synchronized with vanilla's float
	 * {@code deltaTickResidual} field (for example after {@code pause()} / {@code unPause()}
	 * restores {@code pausedDeltaTickResidual}).
	 */
	public static double syncResidual(double preciseResidual, float vanillaResidual) {
		if (!Double.isFinite(preciseResidual)
			|| Math.abs((float) preciseResidual - vanillaResidual) > RESIDUAL_RESYNC_EPSILON) {
			return vanillaResidual;
		}
		return preciseResidual;
	}

	/**
	 * VRR-safe VBlank delta quantizer for locked hardware VSync frames.
	 *
	 * <p>Under hardware VSync, {@code present()} return times wobble slightly with driver wakeup and
	 * GPU queue backpressure (e.g. 14.9 / 18.6 / 16.4 ms on a 60 Hz display) even though scanout
	 * occurs on an exact display period {@code P}. Quantizing game-time deltas to integer multiples
	 * {@code n * P} with a bounded residual accumulator {@code err in [-P/2, +P/2]} removes
	 * camera/entity micro-judder while keeping game time within half a frame of wall time.
	 *
	 * <p>To avoid snapping variable refresh rates, require at least {@value #VRR_LOCK_MIN_SAMPLES}
	 * recent present intervals with at least 90% close to a whole multiple of {@code P}.
	 * The usual 12% tolerance widens at high refresh rates to accommodate driver wakeup jitter.
	 */
	public static final class VsyncDeltaQuantizer {
		private static final int WINDOW = 120;
		private static final int VRR_LOCK_MIN_SAMPLES = 24;
		private static final double VRR_TOLERANCE_FRAC = 0.12;
		// High-refresh (240–360 Hz) displays have 2.78–4.17 ms periods where normal ±0.5–0.7 ms
		// WDDM present wakeup jitter exceeds 12%; allow up to min(22%, 0.75 ms) per-sample while
		// still requiring zero-mean signed bias (<= 2%) so VRR caps never falsely lock.
		private static final double HIGH_REFRESH_VRR_MAX_FRAC = 0.22;
		private static final double HIGH_REFRESH_VRR_JITTER_NS = 750_000.0;
		private static final double VRR_MAX_MEAN_BIAS_FRAC = 0.02;
		private static final int BIAS_RUN_LIMIT = 4;
		private static final int FAST_RETURN_LIMIT = 3;
		private static final double BIAS_RUN_MIN_DRIFT_FRAC = 0.15;
		private static final double UNLOCKED_CORRECTION_FRAC = 0.06;
		private static final double VRR_LOCK_RATIO = 0.90;
		private static final double SNAP_TOLERANCE_FRAC = 0.25;
		private static final int MAX_QUANTIZED_PERIODS = 4;
		private static final long MIN_VALID_PERIOD_NS = 1_000_000L; // 1000 Hz cap sanity
		private static final long MAX_VALID_PERIOD_NS = 50_000_000L; // 20 Hz floor sanity

		private final long[] intervalNs = new long[WINDOW];
		private final byte[] periods = new byte[WINDOW];
		private final boolean[] aligned = new boolean[WINDOW];
		private int ringHead;
		private int ringCount;
		private int alignedCount;
		private int biasRun;
		private int fastReturns;
		private long biasNs;
		private long measuredNs;
		private int measuredPeriods;
		private long lastPresentNs;
		private double errorNs;
		private boolean repaying;
		private int lastRefreshHz;

		public void reset() {
			clearCadence();
			lastPresentNs = 0L;
			resetError();
			lastRefreshHz = 0;
		}

		private void clearCadence() {
			ringHead = 0;
			ringCount = 0;
			alignedCount = 0;
			biasRun = 0;
			fastReturns = 0;
			biasNs = 0;
			measuredNs = 0L;
			measuredPeriods = 0;
		}

		/** Clears only the quantization residual (e.g. on synthetic clock fallback or mode exit). */
		public void resetError() {
			errorNs = 0.0;
			repaying = false;
		}

		/**
		 * Records a post-{@code present()} timestamp under hardware VSync to measure the true
		 * display refresh period and verify fixed-refresh VBlank lock (disengaging on VRR).
		 */
		public void observePresent(long presentNs, int refreshHz) {
			if (refreshHz <= 0) {
				reset();
				return;
			}
			if (refreshHz != lastRefreshHz) {
				reset();
				lastRefreshHz = refreshHz;
			}
			long nominalNs = 1_000_000_000L / refreshHz;
			if (nominalNs < MIN_VALID_PERIOD_NS || nominalNs > MAX_VALID_PERIOD_NS) {
				reset();
				return;
			}
			if (lastPresentNs != 0L) {
				long dt = presentNs - lastPresentNs;
				if (dt > 0L && dt <= nominalNs * 6L) {
					// FIFO Latest Ready can stop blocking while the swapchain stays
					// unchanged. Several frames faster than twice refresh cannot be
					// ordinary wake jitter. Preserve the residual for gradual repayment.
					if (dt < nominalNs / 2 && isFixedRefreshLocked()) {
						if (++fastReturns >= FAST_RETURN_LIMIT) clearCadence();
					} else {
						fastReturns = 0;
					}
					int n = (int) Math.max(1L, (dt + nominalNs / 2) / nominalNs);
					double toleranceNs = Math.max(VRR_TOLERANCE_FRAC * nominalNs,
						Math.min(HIGH_REFRESH_VRR_MAX_FRAC * nominalNs, HIGH_REFRESH_VRR_JITTER_NS));
					long deviation = Math.abs(dt - n * nominalNs);
					boolean measurable = n <= MAX_QUANTIZED_PERIODS && deviation <= SNAP_TOLERANCE_FRAC * nominalNs;
					// The 120-frame mean reacts too slowly to a new near-refresh cap.
					// Require consecutive one-period misses in the same direction:
					// alternating driver wakes and whole missed VBlanks break the run.
					if (n == 1 && deviation <= toleranceNs && deviation > VRR_MAX_MEAN_BIAS_FRAC * nominalNs
							&& isFixedRefreshLocked()) {
						long offset = dt - nominalNs;
						if ((biasNs > 0) != (offset > 0)) {
							biasRun = 0;
							biasNs = 0;
						}
						biasNs += offset;
						biasRun++;
						if (biasRun >= BIAS_RUN_LIMIT && Math.abs(biasNs) >= BIAS_RUN_MIN_DRIFT_FRAC * nominalNs) {
							clearCadence();
						}
					} else {
						biasRun = 0;
						biasNs = 0;
					}
					recordInterval(dt, measurable ? n : 0, measurable && deviation <= toleranceNs);
				} else {
					clearCadence();
				}
			}
			lastPresentNs = presentNs;
		}

		// A late return can be offset by several smaller early returns. Include the
		// entire snap range in the period estimate, but only count close matches
		// toward lock. Otherwise the early returns alone bias the clock fast.
		private void recordInterval(long dt, int count, boolean closeMatch) {
			if (ringCount == WINDOW) {
				if (periods[ringHead] != 0) {
					measuredNs -= intervalNs[ringHead];
					measuredPeriods -= periods[ringHead];
				}
				if (aligned[ringHead]) alignedCount--;
			} else {
				ringCount++;
			}
			intervalNs[ringHead] = dt;
			periods[ringHead] = (byte) count;
			aligned[ringHead] = closeMatch;
			if (closeMatch) alignedCount++;
			if (count != 0) {
				measuredNs += dt;
				measuredPeriods += count;
			}
			ringHead = (ringHead + 1) % WINDOW;
		}

		/**
		 * True when recent present intervals match a fixed-refresh VBlank cadence (non-VRR):
		 * at least 90% close matches and a measured period within 2% of nominal, so a
		 * steady sub-refresh cap such as 225 fps on 240 Hz does not engage quantization.
		 */
		public boolean isFixedRefreshLocked() {
			return ringCount >= VRR_LOCK_MIN_SAMPLES
				&& (double) alignedCount / ringCount >= VRR_LOCK_RATIO
				&& Math.abs(measuredNs * (double) lastRefreshHz - measuredPeriods * 1e9)
					<= VRR_MAX_MEAN_BIAS_FRAC * measuredPeriods * 1e9;
		}

		/** Render-only adjustment when an uncapped FIFO Latest Ready surface can lock to refresh. */
		public long uncappedRenderOffsetNs(RenderDelay delay, float residual, long elapsedNs, boolean tick) {
			if (isFixedRefreshLocked()) {
				delay.reset();
				// The lock check keeps the period within 2% of nominal. Ordinary
				// sub-period waits never need the exact cadence calculation below.
				if (elapsedNs * (double) lastRefreshHz <= 1e9) return 0L;
				// A normal surface wait and its wake jitter are already covered by the
				// quantized cadence. Include slower cadences such as every second refresh.
				long period = Math.round((double) measuredNs / measuredPeriods);
				long ordinary = Math.max(period, measuredNs / ringCount);
				long allowance = ordinary + (long) (SNAP_TOLERANCE_FRAC * period);
				if (elapsedNs <= allowance) return 0L;
				// The next timer step covers at least half its raw interval, even
				// when settling an early wake. Never borrow more from that step.
				return tickRenderOffsetNs(residual, elapsedNs, Math.max(allowance, elapsedNs - elapsedNs / 2));
			}
			if (errorNs != 0) {
				delay.reset();
				return 0L;
			}
			return delay.offsetNs(residual, elapsedNs, tick);
		}

		/** Measured display period in nanoseconds, or the nominal period for {@code refreshHz}. */
		public double effectivePeriodNs(int refreshHz) {
			if (measuredPeriods > 0 && refreshHz == lastRefreshHz) {
				return (double) measuredNs / measuredPeriods;
			}
			return refreshHz > 0 ? 1_000_000_000.0 / refreshHz : 0.0;
		}

		/**
		 * Quantizes a raw frame delta in milliseconds to whole display periods when fixed-refresh
		 * lock is confirmed. On any pass-through (unlocked/VRR, warmup, or spikes exceeding
		 * {@code +/-25%} of a multiple or {@code > 4} periods), settles accumulated error
		 * as the elapsed time allows. A short catch-up frame must still advance the camera.
		 */
		public double quantizeElapsedMs(double rawElapsedMs, int refreshHz) {
			if (!Double.isFinite(rawElapsedMs) || rawElapsedMs < 0.0) {
				resetError();
				return rawElapsedMs;
			}
			if (rawElapsedMs == 0.0) {
				return 0.0;
			}
			double dtNs = rawElapsedMs * 1_000_000.0;
			if (repaying || !isFixedRefreshLocked()) {
				// Spread the remaining phase correction across unlocked frames.
				return settleElapsedMs(dtNs, UNLOCKED_CORRECTION_FRAC);
			}
			double p = effectivePeriodNs(refreshHz);
			if (p < MIN_VALID_PERIOD_NS || p > MAX_VALID_PERIOD_NS) {
				return settleElapsedMs(dtNs, 0.5);
			}
			// Below the two-refresh window only a single refresh can match.
			// Spread the correction on both short returns and the off-cadence
			// frames that follow, even before the present history loses lock.
			if (dtNs < (2.0 - SNAP_TOLERANCE_FRAC) * p && Math.abs(dtNs - p) > SNAP_TOLERANCE_FRAC * p) {
				return settleElapsedMs(dtNs, UNLOCKED_CORRECTION_FRAC);
			}
			// Choose the refresh count from the interval itself. Carrying the
			// clock error into rounding can turn a late single return into two.
			long n = Math.max(1L, Math.round(dtNs / p));
			double quantizedNs = n * p;
			if (n > MAX_QUANTIZED_PERIODS || Math.abs(dtNs - quantizedNs) > SNAP_TOLERANCE_FRAC * p) {
				return settleElapsedMs(dtNs, 0.5);
			}
			double residual = errorNs + dtNs - quantizedNs;
			// Repeated early or late wakes can exhaust the half-refresh margin.
			// Blend into gradual repayment before reaching it. Preserve an opposite
			// wake that already brings the clock back toward wall time.
			double excess = Math.abs(residual) - SNAP_TOLERANCE_FRAC * p;
			if (excess > 0 && Math.abs(residual) >= Math.abs(errorNs)) {
				// Above 3/8 of a refresh, finish repaying the existing error before
				// snapping again. Alternating snap and repayment makes turns pulse.
				if (excess >= p / 8) {
					repaying = true;
					return settleElapsedMs(dtNs, UNLOCKED_CORRECTION_FRAC);
				}
				double weight = excess / (p / 8);
				double limit = UNLOCKED_CORRECTION_FRAC * dtNs;
				double settled = dtNs + Math.clamp(errorNs, -limit, limit);
				quantizedNs += (settled - quantizedNs) * weight;
				residual = errorNs + dtNs - quantizedNs;
			}
			errorNs = residual;
			return quantizedNs * 1.0e-6;
		}

		private double settleElapsedMs(double dtNs, double correctionFraction) {
			// After several early (or late) wakes the correction can exceed a whole short
			// frame. Apply at most half its elapsed time and carry the balance forward.
			double limit = correctionFraction * dtNs;
			double correction = Math.clamp(errorNs, -limit, limit);
			errorNs -= correction;
			if (errorNs == 0.0) repaying = false;
			return (dtNs + correction) * 1.0e-6;
		}

		/** Current bounded residual error in nanoseconds (package/test inspection). */
		public double errorNs() {
			return errorNs;
		}
	}
}
