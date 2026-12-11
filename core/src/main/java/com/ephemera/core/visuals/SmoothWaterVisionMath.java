package com.ephemera.core.visuals;

/**
 * Pure math for sub-tick interpolated underwater vision adaptation.
 *
 * <p>Vanilla {@code LocalPlayer#getWaterVision()} evaluates a piecewise ramp over the integer
 * {@code waterVisionTime} tick counter ({@code 0..600}), stepping at 20 Hz for 5–30 seconds after
 * diving into water. Evaluating the exact same curve at {@code lerp(partialTick, prev, curr)}
 * produces continuous display-refresh transitions while matching vanilla identically at
 * {@code partialTick == 1.0f}.
 */
public final class SmoothWaterVisionMath {
	private static final float MAX_TICKS = 600.0f;
	private static final float FAST_PHASE_TICKS = 100.0f;
	private static final float SLOW_PHASE_TICKS = 500.0f;
	private static final float FAST_WEIGHT = 0.6f;
	private static final float SLOW_WEIGHT = 1.0f - FAST_WEIGHT;

	private SmoothWaterVisionMath() {}

	/**
	 * Computes the interpolated underwater vision factor in {@code [0, 1]} matching vanilla's
	 * {@code LocalPlayer#getWaterVision()} piecewise curve.
	 */
	public static float compute(int prevWaterVisionTime, int currentWaterVisionTime, float partialTick) {
		float pt = Float.isFinite(partialTick) ? Math.max(0.0f, Math.min(1.0f, partialTick)) : 1.0f;
		float time = prevWaterVisionTime + (currentWaterVisionTime - prevWaterVisionTime) * pt;
		if (time >= MAX_TICKS) {
			return 1.0f;
		}
		if (time <= 0.0f) {
			return 0.0f;
		}
		float fast = Math.min(1.0f, time / FAST_PHASE_TICKS);
		float slow = time < FAST_PHASE_TICKS ? 0.0f : Math.min(1.0f, (time - FAST_PHASE_TICKS) / SLOW_PHASE_TICKS);
		return fast * FAST_WEIGHT + slow * SLOW_WEIGHT;
	}
}
