package com.ephemera.core.render;

/**
 * Record layout and reference math of the tick-snapshotted GPU particle path.
 *
 * <p>Each eligible particle is written once per client tick as {@link #RECORD_TEXELS} texels of an
 * {@code RGBA32_UINT} texel buffer: previous position and roll, current position and roll, the UV
 * rectangle, then the packed color, packed light and quad size. Positions are stored relative to a
 * whole-block anchor near the camera, so large world coordinates keep sub-millimetre precision.
 * Every frame then uploads only the visible record indices plus the camera, the
 * {@code anchor - camera} offset and the partial tick.
 *
 * <p>{@link #corner} is the CPU reference of the vertex shader. It follows
 * {@code FastParticleQuadWriter}: the corner order {@code (+,-),(+,+),(-,+),(-,-)} with UVs
 * {@code (u1,v1),(u1,v0),(u0,v0),(u0,v1)}, {@code Quaternionf.transform} normalization, and the
 * vanilla branch that rotates by the interpolated roll only when the current roll is non-zero.
 */
public final class ParticleSnapshotLayout {
	public static final int RECORD_TEXELS = 4;
	public static final int RECORD_BYTES = RECORD_TEXELS * InstanceRecordLayout.TEXEL_BYTES;
	/** Snapshot particles may move at most this far per axis in one tick. */
	public static final double MAX_TICK_STEP = 1.0;
	/** Record term bits: {@code FlameParticle}'s per-frame size curve and light emission. */
	public static final int TERM_FLAME_SIZE = 1, TERM_FLAME_LIGHT = 2;
	public static final int MAX_TERM_AGE = 0x7FFF;

	private ParticleSnapshotLayout() {}

	/** Fourth word of texel 3: term bits, then the age and lifetime the flame terms read. */
	public static int packTerms(int terms, int age, int lifetime) {
		return (terms & 3) | (age & MAX_TERM_AGE) << 2 | (lifetime & MAX_TERM_AGE) << 17;
	}

	/** {@code FlameParticle.getQuadSize}: {@code quadSize * (1 - f * f * 0.5)}, f = (age + t) / lifetime. */
	public static float flameSize(float quadSize, int age, int lifetime, float partialTick) {
		float f = (age + partialTick) / lifetime;
		return quadSize * (1.0F - f * f * 0.5F);
	}

	/** {@code LightCoordsUtil.addSmoothBlockEmission(base, (age + t) / lifetime)}. */
	public static int flameLight(int base, int age, int lifetime, float partialTick) {
		float f = (age + partialTick) / lifetime;
		float e = f < 0f ? 0f : Math.min(f, 1f);
		int block = Math.min((base & 255) + (int) (e * 240.0F), 240);
		return (block & 255) | ((base >> 16) & 255) << 16;
	}

	/** Whole-block anchor, so the anchor offset itself is exact in doubles. */
	public static double anchor(double cameraCoordinate) {
		return Math.floor(cameraCoordinate);
	}

	public static float relative(double coordinate, double anchor) {
		return (float) (coordinate - anchor);
	}

	/** True when a tick step stays within {@link #MAX_TICK_STEP} on every axis. */
	public static boolean smallStep(double xo, double yo, double zo, double x, double y, double z) {
		return Math.abs(x - xo) <= MAX_TICK_STEP && Math.abs(y - yo) <= MAX_TICK_STEP && Math.abs(z - zo) <= MAX_TICK_STEP;
	}

	/**
	 * Camera-relative corner position the shader computes, written to {@code out[0..2]}, with the
	 * corner's UV in {@code out[3..4]}.
	 *
	 * @param rel       {@code [xo, yo, zo, x, y, z]} relative to the anchor
	 * @param offset    {@code anchor - camera}
	 * @param cam       camera rotation quaternion {@code (x, y, z, w)}
	 * @param uv        {@code (u0, u1, v0, v1)}
	 */
	public static void corner(float[] rel, float oRoll, float roll, float size, float[] uv, float[] offset,
			float[] cam, float partialTick, int corner, float[] out) {
		float px = rel[0] + (rel[3] - rel[0]) * partialTick + offset[0];
		float py = rel[1] + (rel[4] - rel[1]) * partialTick + offset[1];
		float pz = rel[2] + (rel[5] - rel[2]) * partialTick + offset[2];
		float qx = cam[0], qy = cam[1], qz = cam[2], qw = cam[3];
		if (roll != 0f) {
			float angle = oRoll + (roll - oRoll) * partialTick;
			float s = (float) Math.sin(angle * 0.5f);
			float c = (float) Math.cos(angle * 0.5f);
			// Quaternionf.rotateZ: q * (0, 0, sin, cos)
			float nx = qx * c + qy * s;
			float ny = qy * c - qx * s;
			float nz = qw * s + qz * c;
			float nw = qw * c - qz * s;
			qx = nx; qy = ny; qz = nz; qw = nw;
		}
		float xx = qx * qx, yy = qy * qy, zz = qz * qz, ww = qw * qw;
		float xy = qx * qy, xz = qx * qz, yz = qy * qz;
		float xw = qx * qw, yw = qy * qw, zw = qz * qw;
		float s = size / (xx + yy + zz + ww);
		float s2 = 2f * s;
		float rx = (xx - yy - zz + ww) * s;
		float ry = (xy + zw) * s2;
		float rz = (xz - yw) * s2;
		float ux = (xy - zw) * s2;
		float uy = (yy - xx - zz + ww) * s;
		float uz = (yz + xw) * s2;
		float sx = corner < 2 ? 1f : -1f;
		float sy = corner == 1 || corner == 2 ? 1f : -1f;
		out[0] = px + sx * rx + sy * ux;
		out[1] = py + sx * ry + sy * uy;
		out[2] = pz + sx * rz + sy * uz;
		out[3] = sx > 0f ? uv[1] : uv[0];
		out[4] = sy > 0f ? uv[2] : uv[3];
	}
}
