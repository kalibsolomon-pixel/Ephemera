package com.ephemera.core.visuals;

/**
 * Pure collision-safe third-person camera zoom-out smoothing math.
 *
 * <p>When an obstacle (wall, tree trunk, low ceiling) brings the camera closer to the player,
 * {@link #step} snaps inward immediately so the camera never clips into geometry. When moving past
 * the obstacle back into open space, the camera eases back out smoothly (~70 ms time constant)
 * instead of jolting backward in a single frame.
 */
public final class CameraZoomSmoothing {
	/** Exponential ease-out time constant (~70 ms): smooth recovery past trees/doorways without feeling sluggish. */
	public static final float TAU_SECONDS = 0.07f;
	/** Snap threshold in blocks so the camera reaches exact vanilla distance cleanly. */
	public static final float SNAP_EPSILON = 0.002f;
	/** Gaps at or above this duration (pauses, first detached frame) snap straight to target. */
	public static final float MAX_DT_SECONDS = 0.25f;
	/** Squared entity displacement threshold (8 blocks) above which teleports snap immediately. */
	public static final double MAX_TELEPORT_DIST_SQ = 64.0;

	private CameraZoomSmoothing() {}

	/**
	 * Advances the third-person camera zoom distance toward {@code clippedDistance}.
	 * Snaps immediately when moving closer ({@code clippedDistance <= current}) so the camera
	 * can never intersect geometry, and eases outward when {@code clippedDistance > current}.
	 */
	public static float step(float current, float clippedDistance, float dtSeconds) {
		float target = (Float.isFinite(clippedDistance) && clippedDistance > 0.0f) ? clippedDistance : 0.0f;
		if (!Float.isFinite(current) || current < 0.0f || dtSeconds >= MAX_DT_SECONDS) {
			return target;
		}
		if (target <= current) {
			return target;
		}
		if (dtSeconds <= 0.0f) {
			return current;
		}
		float diff = target - current;
		if (diff <= SNAP_EPSILON) {
			return target;
		}
		float alpha = 1.0f - (float) Math.exp(-dtSeconds / TAU_SECONDS);
		float next = current + diff * alpha;
		return (target - next) <= SNAP_EPSILON ? target : next;
	}
}
