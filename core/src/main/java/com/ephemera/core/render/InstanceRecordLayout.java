package com.ephemera.core.render;

/**
 * Texel layout of one GPU-instanced model instance in an {@code RGBA32_UINT} texel buffer.
 *
 * <p>Texel 0 holds the tinted ARGB color, the packed lightmap and overlay coordinates and a
 * reserved word. Texel 1 holds the UV mapping {@code (u0, u1 - u0, v0, v1 - v0)} as float bits,
 * which is {@code TextureAtlasSprite.getU/getV} applied to the model UVs. Every drawable part then
 * takes {@link #TEXELS_PER_PART} texels: the three affine rows of the part pose, then the packed
 * normals of the part's +X, +Y and +Z faces and a visibility word.
 *
 * <p>Vanilla quantizes each transformed normal to signed bytes per vertex. Cube faces are
 * axis-aligned, so a part has only three distinct normals and the negative faces are their exact
 * byte negations. Packing them on the CPU with the same {@code Pose.transformNormal} result keeps
 * lighting bit-identical for non-uniform and negative scales.
 */
public final class InstanceRecordLayout {
	public static final int TEXEL_BYTES = 16;
	public static final int HEADER_TEXELS = 2;
	public static final int TEXELS_PER_PART = 4;
	/** Every OpenGL 3.3 and Vulkan device supports at least this many texels per texel buffer. */
	public static final int MIN_MAX_TEXELS = 65536;

	/** Normal codes stored per baked vertex: {@code axis << 1 | negative}. */
	public static final int NORMAL_POS_X = 0, NORMAL_NEG_X = 1, NORMAL_POS_Y = 2, NORMAL_NEG_Y = 3,
		NORMAL_POS_Z = 4, NORMAL_NEG_Z = 5;

	private InstanceRecordLayout() {}

	public static int instanceTexels(int parts) {
		return HEADER_TEXELS + parts * TEXELS_PER_PART;
	}

	public static int instanceBytes(int parts) {
		return instanceTexels(parts) * TEXEL_BYTES;
	}

	/** Texel index (relative to the instance) of the first row of {@code part}. */
	public static int partTexel(int part) {
		return HEADER_TEXELS + part * TEXELS_PER_PART;
	}

	/**
	 * Normal code of an axis-aligned unit normal, or {@code -1} if the normal is not one of the six
	 * axis directions (such geometry stays on the CPU path).
	 */
	public static int normalCode(float x, float y, float z) {
		boolean xAxis = Math.abs(x) == 1f && y == 0f && z == 0f;
		boolean yAxis = x == 0f && Math.abs(y) == 1f && z == 0f;
		boolean zAxis = x == 0f && y == 0f && Math.abs(z) == 1f;
		if (xAxis) return x > 0f ? NORMAL_POS_X : NORMAL_NEG_X;
		if (yAxis) return y > 0f ? NORMAL_POS_Y : NORMAL_NEG_Y;
		if (zAxis) return z > 0f ? NORMAL_POS_Z : NORMAL_NEG_Z;
		return -1;
	}

	/** Vanilla {@code BufferBuilder} normal byte: clamp to [-1, 1], scale by 127, truncate. */
	public static int normalByte(float v) {
		float c = v < -1f ? -1f : Math.min(v, 1f);
		return ((int) (c * 127f)) & 0xFF;
	}

	public static int packNormal(float x, float y, float z) {
		return normalByte(x) | normalByte(y) << 8 | normalByte(z) << 16;
	}

	/**
	 * The normal component the instanced vertex shader produces for {@code code}, given the packed
	 * positive-axis normal of the part. Equals the {@code RGBA8_SNORM} fetch of vanilla's byte.
	 */
	public static float decodeNormal(int packedAxis, int component, int code) {
		int b = (byte) (packedAxis >>> (component * 8));
		if ((code & 1) != 0) {
			b = -b;
		}
		return Math.max(b / 127f, -1f);
	}

	/** {@code (packed & 0xFFFF, packed >> 16)} as the signed shorts vanilla writes for UV1/UV2. */
	public static int lowShort(int packed) {
		return (short) packed;
	}

	public static int highShort(int packed) {
		return (short) (packed >>> 16);
	}
}
