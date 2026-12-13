package com.ephemera.core.visuals;

/**
 * Pure-Java math for Ephemera's single interpolated held-item terrain light.
 *
 * <p>Keeps smoothing, radius scaling, wall-safe origin fallback, and shader uniform packing testable
 * without Minecraft runtime dependencies.
 */
public final class HeldWorldLightMath {
	public static final float DEFAULT_RADIUS = 8.5f;
	public static final float MIN_RADIUS = 4.0f;
	public static final float MAX_RADIUS = 12.0f;
	public static final float DEFAULT_STRENGTH = 0.85f;
	public static final float MIN_STRENGTH = 0.25f;
	public static final float MAX_STRENGTH = 1.0f;
	/** Exponential smoothing time constant (~65 ms) for held-item hotbar switches. */
	private static final float FADE_TAU_SECONDS = 0.065f;
	private static final float EPSILON = 0.01f;
	/** Time constant (~50 ms) for gliding the light origin across hand switches and wall probes. */
	public static final float POSITION_TAU_SECONDS = 0.050f;
	/** Origin jumps farther than this (teleport, respawn, dimension change) snap instead of gliding. */
	public static final double SNAP_DISTANCE = 4.0;
	/** Probe fractions from the eye (0) toward the hand (1), furthest first; the eye itself is last. */
	private static final double[] WALL_PROBE_T = {1.0, 0.6, 0.25, 0.0};
	public static final int WALL_PROBE_STEPS = WALL_PROBE_T.length;

	/** Solid-block test used by {@link #probeWallSafe}; implementations must not allocate. */
	@FunctionalInterface
	public interface SolidProbe {
		boolean solidAt(double x, double y, double z);
	}

	private HeldWorldLightMath() {}

	/**
	 * Frame-rate-independent exponential blend weight toward a target for a frame of
	 * {@code dtSeconds} with time constant {@code tauSeconds}: 0 for no time, 1 for long stalls.
	 */
	public static double dampAlpha(float dtSeconds, float tauSeconds) {
		if (!Float.isFinite(dtSeconds) || dtSeconds <= 0.0f) {
			return 0.0;
		}
		if (dtSeconds >= 0.5f || !(tauSeconds > 0.0f)) {
			return 1.0;
		}
		return 1.0 - Math.exp(-dtSeconds / tauSeconds);
	}

	/** True when the origin moved too far to glide (teleport, respawn, dimension change). */
	public static boolean shouldSnap(double dx, double dy, double dz) {
		double d2 = dx * dx + dy * dy + dz * dz;
		return !(d2 <= SNAP_DISTANCE * SNAP_DISTANCE);
	}

	/** Probe fraction for {@code step} in {@code [0, WALL_PROBE_STEPS)}. */
	public static double wallProbeT(int step) {
		return WALL_PROBE_T[step];
	}

	/**
	 * Picks the furthest point from the eye toward the hand (fractions 1, 0.6, 0.25) that is not
	 * inside a solid block, falling back to the eye itself. Walking up to a wall pulls the light
	 * in step by step instead of jumping straight back to the eye. Writes {@code x, y, z} into
	 * {@code out} and returns the chosen fraction.
	 */
	public static double probeWallSafe(double eyeX, double eyeY, double eyeZ, double handX, double handY, double handZ,
			SolidProbe solid, double[] out) {
		double t = 0.0;
		for (int step = 0; step < WALL_PROBE_STEPS - 1; step++) {
			double candidate = WALL_PROBE_T[step];
			if (!solid.solidAt(eyeX + (handX - eyeX) * candidate, eyeY + (handY - eyeY) * candidate, eyeZ + (handZ - eyeZ) * candidate)) {
				t = candidate;
				break;
			}
		}
		out[0] = eyeX + (handX - eyeX) * t;
		out[1] = eyeY + (handY - eyeY) * t;
		out[2] = eyeZ + (handZ - eyeZ) * t;
		return t;
	}

	/** A damped hand can lag behind the wall probe when walking into a corner.
	 * Recheck only if it entered a different block from the known-safe point. */
	public static boolean dampedOriginBlocked(double[] safe, double x, double y, double z, SolidProbe solid) {
		return (Math.floor(x) != Math.floor(safe[0]) || Math.floor(y) != Math.floor(safe[1])
			|| Math.floor(z) != Math.floor(safe[2])) && solid.solidAt(x, y, z);
	}

	public static float clampRadius(float radius) {
		if (!Float.isFinite(radius) || radius <= 0.0f) {
			return DEFAULT_RADIUS;
		}
		return Math.max(MIN_RADIUS, Math.min(MAX_RADIUS, radius));
	}

	public static float clampStrength(float strength) {
		if (!Float.isFinite(strength) || strength <= 0.0f) {
			return DEFAULT_STRENGTH;
		}
		return Math.max(MIN_STRENGTH, Math.min(MAX_STRENGTH, strength));
	}

	/**
	 * Smoothly approaches {@code targetLevel} (0..15) using frame-rate-independent exponential
	 * damping so switching to or away from a torch glides instead of snapping.
	 */
	public static float smoothLevel(float currentLevel, float targetLevel, float dtSeconds) {
		float clampedTarget = Math.max(0.0f, Math.min(15.0f, targetLevel));
		float clampedCurrent = Math.max(0.0f, Math.min(15.0f, currentLevel));
		if (clampedCurrent == clampedTarget || !Float.isFinite(dtSeconds) || dtSeconds <= 0.0f) {
			return clampedCurrent;
		}
		return blendLevel(clampedCurrent, clampedTarget, fadeFactor(dtSeconds));
	}

	static float fadeFactor(float dtSeconds) {
		if (!(dtSeconds > 0.0f)) return 0.0f;
		return dtSeconds >= 0.5f ? 1.0f : 1.0f - (float) Math.exp(-dtSeconds / FADE_TAU_SECONDS);
	}

	static float blendLevel(float clampedCurrent, float clampedTarget, float alpha) {
		if (alpha == 1.0f) return clampedTarget;
		float next = clampedCurrent + (clampedTarget - clampedCurrent) * alpha;
		return Math.abs(next - clampedTarget) < EPSILON ? clampedTarget : next;
	}

	/**
	 * Computes effective world radius in blocks for an item with light level {@code level} (0..15).
	 * Scales proportionally to the item's emission so a redstone torch (7) has a smaller halo than
	 * a torch (14) or lantern (15), keeping the radius tight to limit wall leaking.
	 */
	public static float effectiveRadius(float level, float configuredMaxRadius) {
		if (level <= 0.001f) {
			return 0.0f;
		}
		float maxR = clampRadius(configuredMaxRadius);
		float scale = Math.max(0.40f, Math.min(1.0f, level / 15.0f));
		return maxR * scale;
	}

	/**
	 * Converts an effective light level (0..15) and strength multiplier into Minecraft's packed
	 * lightmap block-light coordinate range ({@code 0..240}), matching {@code UV2.x}.
	 */
	public static float blockLight240(float level, float configuredStrength) {
		if (level <= 0.001f) {
			return 0.0f;
		}
		float s = clampStrength(configuredStrength);
		return Math.min(240.0f, Math.max(0.0f, level * s * 16.0f));
	}

	/**
	 * Evaluates the quadratic falloff contribution in {@code UV2.x} space ({@code 0..240}) at
	 * {@code distance} blocks from the held light. Matches the GLSL terrain shader formula.
	 */
	public static float evaluateLight240(float distance, float radius, float blockLight240) {
		if (blockLight240 <= 0.001f || radius <= 0.001f || distance >= radius) {
			return 0.0f;
		}
		float t = Math.max(0.0f, 1.0f - (distance / radius));
		return Math.min(240.0f, blockLight240 * t * t);
	}
}
