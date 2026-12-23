package com.ephemera.core.pacing;

/**
 * Render-only recovery for a pause between camera sampling and submission.
 * Work before the sample is already covered by RenderDelay. Never change the
 * simulation clock, predict the next pose, or postpone input.
 */
public final class UncappedMotion {
	private static final long TICK_NS = 50_000_000L;
	private long sampleNs, poseNs, typicalTailNs, periodNs, lagNs;
	private long recoveryNs;

	public void reset() {
		sampleNs = poseNs = typicalTailNs = periodNs = lagNs = 0;
		recoveryNs = 0;
	}

	/** Called only for normal-speed, foreground, free-running frames. */
	public long sample(long gameNs, long nowNs, float residual, long offsetNs, int hz) {
		if (hz <= 0 || !(residual >= 0 && residual < 1)) {
			reset();
			return offsetNs;
		}
		long period = 1_000_000_000L / hz;
		long step = gameNs + offsetNs - poseNs;
		if (sampleNs != 0 || period != periodNs || step <= 0 || step >= TICK_NS) reset();
		periodNs = period;
		sampleNs = nowNs;
		poseNs = gameNs + offsetNs;
		if (recoveryNs > 0 || lagNs > 0) {
			// Repay previous lag gradually even if a second, smaller stall arrives.
			// Never withhold more than half of the new camera step.
			lagNs = Math.max(lagNs - step / 3, Math.min(recoveryNs, step / 2));
			recoveryNs = 0;
		}
		if (lagNs == 0) return offsetNs;
		// Stay inside the current tick and settle before the next pose pair.
		long phase = Math.clamp((long) (residual * (double) TICK_NS) + offsetNs, 0L, TICK_NS);
		lagNs = Math.min(lagNs, Math.min(phase, (TICK_NS - phase) / 3));
		return offsetNs - lagNs;
	}

	/** Distinguish an isolated long render from a consistently slow scene. */
	public boolean beforePresent(long nowNs) {
		long tail = nowNs - sampleNs;
		if (sampleNs == 0 || tail <= 0 || tail >= TICK_NS) {
			reset();
			return false;
		}
		sampleNs = 0;
		// Ease into recovery only for an unusually long render. At 240 Hz the
		// old 6.25 ms cutoff could shift the next camera step by over 3 ms.
		long threshold = Math.max(periodNs / 2, typicalTailNs * 3);
		recoveryNs = typicalTailNs > 0 && typicalTailNs < periodNs
			? Math.clamp(tail - threshold, 0L, periodNs) : 0L;
		typicalTailNs = typicalTailNs == 0 ? tail : typicalTailNs + (tail - typicalTailNs) / 8;
		return recoveryNs > 0;
	}
}
