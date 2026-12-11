package com.ephemera.core.terrain;

/**
 * Flat-array six-plane frustum and fog-distance culling math.
 *
 * <p>Planes are stored as {@code (a, b, c, d)} with the inside satisfying
 * {@code a*x + b*y + c*z + d >= 0}. The AABB test picks the box corner furthest along
 * each plane normal with arithmetic selects, so the per-plane work is branch-free; the
 * six results are combined before the single return branch.
 *
 * <p>The fog helpers mirror the vanilla terrain shader: the final fog factor is the
 * maximum of a spherical environmental term and a cylindrical render-distance term, so a
 * box is completely fogged when either distance is past its fog end at every point.
 */
public final class FastFrustumMath {
	private final float[] planes = new float[24];
	private final float[] planeL1 = new float[6];

	/** Sets plane {@code i} (0..5). */
	public void setPlane(int i, float a, float b, float c, float d) {
		int o = i << 2;
		planes[o] = a;
		planes[o + 1] = b;
		planes[o + 2] = c;
		planes[o + 3] = d;
		planeL1[i] = Math.abs(a) + Math.abs(b) + Math.abs(c);
	}

	/** True when the box intersects or lies inside all six planes. */
	public boolean intersectsAabb(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
		float[] p = planes;
		int outside = 0;
		for (int o = 0; o < 24; o += 4) {
			float a = p[o], b = p[o + 1], c = p[o + 2], d = p[o + 3];
			float x = a >= 0f ? maxX : minX;
			float y = b >= 0f ? maxY : minY;
			float z = c >= 0f ? maxZ : minZ;
			outside |= (a * x + b * y + c * z + d < 0f) ? 1 : 0;
		}
		return outside == 0;
	}

	/**
	 * Single-pass cube-vs-frustum test using precomputed plane L1 norms ({@code |a|+|b|+|c|}).
	 * Equivalent to {@code intersectsAabb(cx - r, cy - r, cz - r, cx + r, cy + r, cz + r)} for {@code r >= 0},
	 * since {@code max_{sx,sy,sz in {-1,+1}} (a*(cx+sx*r) + b*(cy+sy*r) + c*(cz+sz*r) + d) == a*cx + b*cy + c*cz + d + r*(|a|+|b|+|c|)}.
	 */
	public boolean intersectsCube(float cx, float cy, float cz, float halfExtent) {
		float[] p = planes;
		float[] l1 = planeL1;
		for (int i = 0; i < 6; i++) {
			int o = i << 2;
			float dist = Math.fma(p[o], cx, Math.fma(p[o + 1], cy, Math.fma(p[o + 2], cz, p[o + 3])));
			if (dist + halfExtent * l1[i] < 0f) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Effective fog end distance matching vanilla {@code fog.glsl}'s {@code linear_fog_value}, which
	 * checks {@code distance <= fogStart} before {@code distance >= fogEnd}. When {@code fogStart >= fogEnd}
	 * or either bound is non-finite (e.g. custom datapack environment attributes), vanilla draws zero fog
	 * up to {@code fogStart}, so section culling must disable that fog term by returning {@link Float#MAX_VALUE}.
	 */
	public static float effectiveFogEnd(float fogStart, float fogEnd) {
		if (!Float.isFinite(fogStart) || !Float.isFinite(fogEnd) || fogStart >= fogEnd) {
			return Float.MAX_VALUE;
		}
		return fogEnd;
	}

	/**
	 * True when every point of the camera-relative box is fully fogged: its spherical
	 * distance is at least {@code environmentalEnd} or its cylindrical distance is at
	 * least {@code renderDistanceEnd}.
	 */
	public static boolean isFullyFogged(double minX, double minY, double minZ, double maxX, double maxY, double maxZ,
										float environmentalEnd, float renderDistanceEnd) {
		double dx = minX > 0.0 ? minX : (maxX < 0.0 ? -maxX : 0.0);
		double dy = minY > 0.0 ? minY : (maxY < 0.0 ? -maxY : 0.0);
		double dz = minZ > 0.0 ? minZ : (maxZ < 0.0 ? -maxZ : 0.0);
		double horizSq = dx * dx + dz * dz;
		if (Float.isFinite(environmentalEnd) && environmentalEnd < Float.MAX_VALUE) {
			if (environmentalEnd <= 0.0f) {
				return true;
			}
			double env = environmentalEnd;
			if (horizSq + dy * dy >= env * env) {
				return true;
			}
		}
		if (Float.isFinite(renderDistanceEnd) && renderDistanceEnd < Float.MAX_VALUE) {
			if (renderDistanceEnd <= 0.0f) {
				return true;
			}
			double rd = renderDistanceEnd;
			return dy >= rd || horizSq >= rd * rd;
		}
		return false;
	}
}
