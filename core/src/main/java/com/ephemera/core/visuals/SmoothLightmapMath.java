package com.ephemera.core.visuals;

/**
 * Pure math helpers for smooth sub-tick lightmap transitions.
 *
 * <p>Quantizes {@code partialTick} into discrete sub-steps per 20 Hz game tick (80 Hz at 4 steps)
 * so transitions glide 4x smoother than vanilla while capping lightmap extraction/upload rate at
 * <=80 Hz even at 1,000+ FPS — keeping Ephemera's lightmap input cache effective on high-FPS runs.
 */
public final class SmoothLightmapMath {
	/** 4 sub-steps per 20 Hz tick = 80 Hz lightmap update cadence (12.5 ms step vs vanilla's 50 ms). */
	public static final int SUB_STEPS_PER_TICK = 4;

	private static final float INV_SUB_STEPS = 1.0f / SUB_STEPS_PER_TICK;

	private SmoothLightmapMath() {}

	/**
	 * Monotonically quantizes a live {@code partialTick} in {@code [0, 1]} to {@link #SUB_STEPS_PER_TICK}
	 * evenly spaced sub-steps ({@code 0.0, 0.25, 0.5, 0.75}), preserving exact {@code 1.0f} (e.g.
	 * under {@code /tick freeze} or vanilla calls).
	 */
	public static float quantizePartialTick(float partialTick) {
		if (!Float.isFinite(partialTick) || partialTick <= 0.0f) {
			return 0.0f;
		}
		if (partialTick >= 1.0f) {
			return 1.0f;
		}
		return (float) Math.floor(partialTick * SUB_STEPS_PER_TICK) * INV_SUB_STEPS;
	}

	/**
	 * Converts a forward-advancing {@code partialTick} into the phase argument expected by vanilla's
	 * {@code LightmapRenderStateExtractor#calculateDarknessScale(LivingEntity, float, float)}.
	 *
	 * <p>Vanilla computes {@code cos((entity.tickCount - arg) * pi * 0.025)} and passes constant
	 * {@code 1.0f} (phase {@code tickCount - 1}). Passing a live {@code pt} directly would move the
	 * phase backwards from {@code tickCount} to {@code tickCount - 1} during each tick and jump
	 * forward by 2 at the next tick. Returning {@code 2.0f - pt} makes the phase
	 * {@code (tickCount - 2) + pt}: strictly continuous forward across tick boundaries and identical
	 * to vanilla at {@code pt == 1.0f}.
	 */
	public static float darknessPulseArg(float partialTick) {
		if (!Float.isFinite(partialTick)) {
			return 1.0f;
		}
		float clamped = Math.max(0.0f, Math.min(1.0f, partialTick));
		return 2.0f - clamped;
	}
}
