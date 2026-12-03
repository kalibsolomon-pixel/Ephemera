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
		long argDeltaMs = currentMs - lastMs;
		if (!initialized) {
			return (double) argDeltaMs;
		}
		long nsDelta = nowNs - lastNs;
		if (nsDelta < 0L || nsDelta > MAX_WALL_STEP_NS) {
			return (double) argDeltaMs;
		}
		long wallDeltaMs = nsDelta / 1_000_000L;
		if (Math.abs(argDeltaMs - wallDeltaMs) > WALL_CLOCK_TOLERANCE_MS) {
			return (double) argDeltaMs;
		}
		return nsDelta * 1.0e-6;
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
