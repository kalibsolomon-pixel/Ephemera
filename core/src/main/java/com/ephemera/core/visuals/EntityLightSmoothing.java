package com.ephemera.core.visuals;

/**
 * Pure temporal smoothing math for entity lightmap channels (0..240 smooth lightmap units).
 *
 * <p>Eliminates jarring whole-level brightness pops when mobs, items, or the player walk across
 * block boundaries (under trees, into caves, past torches) without introducing spatial wall-bleed
 * artifacts. Snaps immediately on first sample, teleports, level changes, or long pauses.
 */
public final class EntityLightSmoothing {
	/** Exponential time constant (~90 ms): fast enough for sprinting through doorways, smooth across block steps. */
	public static final float TAU_SECONDS = 0.09f;
	/** Snap threshold in 0..240 smooth lightmap units (half a step so rounded integer output reaches exact target). */
	public static final float SNAP_EPSILON = 0.5f;
	/** Gaps at or above this duration (pauses, offscreen culling, re-enabling) snap straight to target. */
	public static final float MAX_DT_SECONDS = 0.5f;
	/** Squared displacement threshold (4 blocks) above which teleporting entities snap immediately. */
	public static final double MAX_TELEPORT_DIST_SQ = 16.0;
	/** Block-light jump threshold (8 light levels = 128 smooth units): snaps sudden ignition / torch placement. */
	public static final float BLOCK_JUMP_SNAP = 128.0f;

	private EntityLightSmoothing() {}

	/** Exponential smoothing factor for {@code dtSeconds} (0 for non-positive, 1 for {@code >= MAX_DT_SECONDS}). */
	public static float alpha(float dtSeconds) {
		if (dtSeconds <= 0.0f) {
			return 0.0f;
		}
		if (dtSeconds >= MAX_DT_SECONDS) {
			return 1.0f;
		}
		return 1.0f - (float) Math.exp(-dtSeconds / TAU_SECONDS);
	}

	/**
	 * Advances a smoothed light channel (0..240) toward {@code target} using a precomputed smoothing
	 * factor from {@link #alpha(float)}, avoiding repeated {@code Math.exp} calls across entities on the same frame.
	 */
	public static float stepWithAlpha(float current, float target, float alpha) {
		float clampedTarget = clamp240(target);
		if (!Float.isFinite(current) || current < 0.0f || alpha >= 1.0f) {
			return clampedTarget;
		}
		if (alpha <= 0.0f) {
			return clamp240(current);
		}
		float diff = clampedTarget - current;
		if (Math.abs(diff) <= SNAP_EPSILON) {
			return clampedTarget;
		}
		float next = current + diff * alpha;
		if (Math.abs(clampedTarget - next) <= SNAP_EPSILON) {
			return clampedTarget;
		}
		return clamp240(next);
	}

	/**
	 * Advances a smoothed light channel (0..240) toward {@code target} over {@code dtSeconds}.
	 * Non-positive {@code dtSeconds} returns {@code current} unchanged (same-frame repeat calls);
	 * non-finite {@code current} or {@code dtSeconds >= MAX_DT_SECONDS} snaps to {@code target}.
	 */
	public static float step(float current, float target, float dtSeconds) {
		return stepWithAlpha(current, target, alpha(dtSeconds));
	}

	private static float clamp240(float value) {
		if (!Float.isFinite(value) || value <= 0.0f) {
			return 0.0f;
		}
		return Math.min(240.0f, value);
	}
}
