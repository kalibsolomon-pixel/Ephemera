package com.ephemera.core.visuals;

/**
 * Pure frame-rate-independent exponential smoothing for dynamic FOV modifier transitions
 * (sprinting, bow draw, speed/slowness effects, flight, and spyglass zoom).
 *
 * <p>Uses {@code TAU_SECONDS = 0.05 / ln(2)} (~0.072135 s), the exact continuous-time equivalent
 * of vanilla's 20 Hz {@code fovModifier += (target - fovModifier) * 0.5f} clamped to
 * {@code [0.1f, 1.5f]}: identical overall transition speed with zero 20 Hz velocity kinks on
 * high-refresh displays.
 */
public final class CameraFovSmoothing {
	/** Exact continuous-time equivalent of vanilla's 0.5x decay per 50 ms game tick. */
	public static final float TAU_SECONDS = (float) (0.05 / Math.log(2.0));
	public static final float MIN_MODIFIER = 0.1f;
	public static final float MAX_MODIFIER = 1.5f;
	public static final float MAX_DT_SECONDS = 0.10f;
	public static final float SNAP_EPSILON = 1.0e-4f;

	private CameraFovSmoothing() {}

	/** Clamps a raw FOV modifier to vanilla's {@code [0.1f, 1.5f]} range. */
	public static float clamp(float value) {
		if (!Float.isFinite(value)) {
			return 1.0f;
		}
		return Math.max(MIN_MODIFIER, Math.min(MAX_MODIFIER, value));
	}

	/**
	 * Advances the smoothed FOV modifier toward {@code target} over {@code dtSeconds}, matching
	 * vanilla's clamp range and per-tick half-life.
	 */
	public static float step(float current, float target, float dtSeconds) {
		float clampedTarget = clamp(target);
		if (!Float.isFinite(current)) {
			return clampedTarget;
		}
		float clampedCurrent = clamp(current);
		float diff = clampedTarget - clampedCurrent;
		if (Math.abs(diff) <= SNAP_EPSILON) {
			return clampedTarget;
		}
		if (!Float.isFinite(dtSeconds) || dtSeconds <= 0.0f) {
			return clampedCurrent;
		}
		float dt = Math.min(dtSeconds, MAX_DT_SECONDS);
		float alpha = 1.0f - (float) Math.exp(-dt / TAU_SECONDS);
		float next = clamp(clampedCurrent + diff * alpha);
		if (Math.abs(clampedTarget - next) <= SNAP_EPSILON) {
			return clampedTarget;
		}
		return next;
	}
}
