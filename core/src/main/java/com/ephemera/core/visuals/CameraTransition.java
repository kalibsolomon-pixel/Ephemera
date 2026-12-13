package com.ephemera.core.visuals;

/**
 * Continuous version of the camera's half-distance-per-tick interpolation.
 * Keep the value at the tick boundary in double precision. Sampling another
 * frame between two ticks must never change the path of the transition.
 */
public final class CameraTransition {
	private int source;
	private int tick;
	private float target;
	private float visible;
	private double origin;
	private float originPhase;
	private boolean initialized;

	public void reset() {
		initialized = false;
	}

	public static float clampFov(float modifier) {
		return Float.isFinite(modifier) ? Math.clamp(modifier, 0.1f, 1.5f) : 1.0f;
	}

	public float sample(int source, int tick, float partialTick, float desired, boolean paused) {
		if (!Float.isFinite(desired)) return initialized ? visible : 0.0f;
		int ticks = tick - this.tick;
		if (!initialized || this.source != source || ticks < 0) {
			initialized = true;
			this.source = source;
			this.tick = tick;
			target = desired;
			origin = desired;
			originPhase = 0;
			return visible = desired;
		}
		if (paused || !Float.isFinite(partialTick)) return visible;
		float phase = Math.clamp(partialTick, 0.0f, 1.0f);
		if (ticks > 0) {
			// Finish the old pose up to this tick before applying its new target.
			// A frame that straddles the tick only spends 'phase' in the new pose.
			if (origin != target) {
				origin = at(ticks - (double) originPhase);
				if ((float) origin == target) origin = target;
			}
			this.tick = tick;
			target = desired;
			originPhase = 0;
		} else if (desired != target) {
			// A perspective or option change can arrive between simulation ticks.
			origin = at(phase - originPhase);
			originPhase = phase;
			target = desired;
		}
		return visible = (float) at(phase - originPhase);
	}

	private double at(double elapsedTicks) {
		if (origin == target || elapsedTicks <= 0) return origin;
		double remaining = elapsedTicks == 1.0 ? 0.5 : Math.exp(-Math.log(2.0) * elapsedTicks);
		return target + (origin - target) * remaining;
	}
}
