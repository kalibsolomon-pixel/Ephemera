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

	private static boolean wallClockAgrees(long currentMs, long lastMs, long nowNs, long lastNs) {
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
}
