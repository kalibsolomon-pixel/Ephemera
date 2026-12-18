package com.ephemera.core.pacing;

/**
 * Render-only recovery for a pause between camera sampling and submission.
 * Work before the sample is already covered by RenderDelay. Never change the
 * simulation clock, predict the next pose, or postpone input.
 */
public final class UncappedMotion {
	private static final long TICK_NS = 50_000_000L;
	private long sampleNs, poseNs, typicalTailNs, periodNs, lagNs;
	private boolean late;

	public void reset() {
		sampleNs = poseNs = typicalTailNs = periodNs = lagNs = 0;
		late = false;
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
		if (late) {
			// Leave at least half of the catch-up step on this frame. Bound
			// the total displacement to one refresh even after multiple stalls.
			lagNs = Math.min(period, step / 2);
			late = false;
		} else if (lagNs > 0) {
			lagNs = Math.max(0, lagNs - step / 3);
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
		late = typicalTailNs > 0 && typicalTailNs < periodNs
			&& tail > periodNs * 3 / 2 && tail > typicalTailNs * 3;
		typicalTailNs = typicalTailNs == 0 ? tail : typicalTailNs + (tail - typicalTailNs) / 8;
		return late;
	}
}
