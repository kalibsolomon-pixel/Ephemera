package com.ephemera.core.visuals;

/**
 * Pure frame-rate-independent exponential smoothing for camera eye height (crouch, swim, crawl,
 * elytra transitions).
 *
 * <p>Uses {@code TAU_SECONDS = 0.05 / ln(2)} (~0.072135 s), the exact continuous-time equivalent
 * of vanilla's 20 Hz {@code eyeHeight += (target - eyeHeight) * 0.5f}: after every 50 ms tick the
 * remaining gap is identically halved (zero gameplay or PvP sluggishness), while eliminating the
 * 20 Hz piecewise-linear velocity kinks visible on high-refresh displays.
 */
public final class CameraEyeHeightSmoothing {
	/** Exact continuous-time equivalent of vanilla's 0.5x decay per 50 ms game tick. */
	public static final float TAU_SECONDS = (float) (0.05 / Math.log(2.0));
	/** Clamp wall-clock frame delta so pauses or stalls never produce wild jumps. */
	public static final float MAX_DT_SECONDS = 0.10f;
	/** Snap directly onto target once within 0.1 mm so eye height settles cleanly. */
	public static final float SNAP_EPSILON = 1.0e-4f;

	private CameraEyeHeightSmoothing() {}

	/**
	 * Advances the smoothed camera eye height toward {@code target} over {@code dtSeconds}.
	 */
	public static float step(float current, float target, float dtSeconds) {
		if (!Float.isFinite(current) || !Float.isFinite(target)) {
			return Float.isFinite(target) ? target : 0.0f;
		}
		float diff = target - current;
		if (Math.abs(diff) <= SNAP_EPSILON) {
			return target;
		}
		if (!Float.isFinite(dtSeconds) || dtSeconds <= 0.0f) {
			return current;
		}
		float dt = Math.min(dtSeconds, MAX_DT_SECONDS);
		float alpha = 1.0f - (float) Math.exp(-dt / TAU_SECONDS);
		float next = current + diff * alpha;
		if (Math.abs(target - next) <= SNAP_EPSILON) {
			return target;
		}
		return next;
	}
}
