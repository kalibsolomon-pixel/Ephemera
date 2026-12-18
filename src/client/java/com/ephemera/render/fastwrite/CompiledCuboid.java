package com.ephemera.render.fastwrite;

import net.minecraft.client.model.geom.ModelPart;
import org.joml.Vector3fc;

import static java.lang.Float.floatToRawIntBits;
import static org.joml.Math.fma;

/**
 * Precompiled axis-aligned box description of a {@link ModelPart.Cube}, verified bit-for-bit
 * against the cube's polygons at construction time. Enables 3-edge-vector 8-corner derivation
 * and zero-loop native-memory emission in {@link FastCuboidWriter}.
 */
public final class CompiledCuboid {
	// Normal axis codes matching the 6 signed axes.
	static final int POS_X = 0, NEG_X = 1, POS_Y = 2, NEG_Y = 3, POS_Z = 4, NEG_Z = 5;
	// Canonical 6-face ModelPart.Cube topology tags verified bit-for-bit at compile time.
	static final byte CANONICAL_NONE = 0;
	static final byte CANONICAL_UNMIRRORED_6 = 1;
	static final byte CANONICAL_MIRRORED_6 = 2;

	final float x0, y0, z0;
	final float dx, dy, dz;
	final int faceCount;
	/** Bitmask of axes used by present faces: bit0=X, bit1=Y, bit2=Z. */
	final int axisMask;
	/** Canonical 6-face layout tag ({@link #CANONICAL_NONE}, {@link #CANONICAL_UNMIRRORED_6}, {@link #CANONICAL_MIRRORED_6}). */
	final byte canonicalKind;
	/** Packed 4 corner indices (4 bits each, 0..7 = bit0:x1, bit1:y1, bit2:z1) per face. */
	final int[] cornerPacks;
	/** Normal code (0..5) per face. */
	final byte[] normalCodes;
	/** Flat UV pairs (8 floats per face: u0,v0, u1,v1, u2,v2, u3,v3). */
	final float[] uvs;
	/** Little-endian packed UV pairs (4 longs per face: (vBits << 32) | (uBits & 0xFFFFFFFFL)). */
	final long[] packedUvs;
	/** Thread-safe 2-slot MRU cache of sprite-remapped packed UVs for SpriteExpander models (chests, beds, banners, shulkers). */
	private volatile RemappedUvs remappedUvs0;
	private volatile RemappedUvs remappedUvs1;

	private static final class RemappedUvs {
		final int u0Bits, duBits, v0Bits, dvBits;
		final long[] packedUvs;

		RemappedUvs(int u0Bits, int duBits, int v0Bits, int dvBits, long[] packedUvs) {
			this.u0Bits = u0Bits;
			this.duBits = duBits;
			this.v0Bits = v0Bits;
			this.dvBits = dvBits;
			this.packedUvs = packedUvs;
		}

		boolean matches(int u0, int du, int v0, int dv) {
			return this.u0Bits == u0 && this.duBits == du && this.v0Bits == v0 && this.dvBits == dv;
		}
	}

	/**
	 * Returns little-endian packed UVs remapped by {@code fma(u, du, u0)} and {@code fma(v, dv, v0)},
	 * cached in a 2-slot immutable MRU keyed by exact raw float bits so atlas-expanded entity/block-entity
	 * cuboids (chests, beds, banners, shields, shulkers, bells) use the 64-bit register-only entity emitter.
	 */
	long[] packedUvsRemapped(float u0, float du, float v0, float dv) {
		int u0Bits = floatToRawIntBits(u0);
		int duBits = floatToRawIntBits(du);
		int v0Bits = floatToRawIntBits(v0);
		int dvBits = floatToRawIntBits(dv);
		RemappedUvs r0 = this.remappedUvs0;
		if (r0 != null && r0.matches(u0Bits, duBits, v0Bits, dvBits)) {
			return r0.packedUvs;
		}
		RemappedUvs r1 = this.remappedUvs1;
		if (r1 != null && r1.matches(u0Bits, duBits, v0Bits, dvBits)) {
			this.remappedUvs1 = r0;
			this.remappedUvs0 = r1;
			return r1.packedUvs;
		}
		float[] src = this.uvs;
		int count = this.packedUvs.length;
		long[] dst = new long[count];
		for (int i = 0, uvOff = 0; i < count; i++, uvOff += 2) {
			float ru = fma(src[uvOff], du, u0);
			float rv = fma(src[uvOff + 1], dv, v0);
			dst[i] = (floatToRawIntBits(ru) & 0xFFFFFFFFL) | ((long) floatToRawIntBits(rv) << 32);
		}
		RemappedUvs created = new RemappedUvs(u0Bits, duBits, v0Bits, dvBits, dst);
		this.remappedUvs1 = r0;
		this.remappedUvs0 = created;
		return dst;
	}
	/** Original polygon array identity + snapshot fields for full mutation detection. */
	private final ModelPart.Polygon[] sourcePolygons;
	private final ModelPart.Polygon[] snapPolygons;
	private final ModelPart.Vertex[][] snapVertices;
	private final ModelPart.Vertex[] snapVertsFlat;
	private final float[] snapNormX;
	private final float[] snapNormY;
	private final float[] snapNormZ;
	/** Render-thread-only frame stamp for per-frame validation reuse inside vanilla ModelFeatureRenderer scopes. */
	private long validatedFrame;

	private CompiledCuboid(float x0, float y0, float z0, float dx, float dy, float dz,
			int faceCount, int axisMask, byte canonicalKind, int[] cornerPacks, byte[] normalCodes, float[] uvs, long[] packedUvs,
			ModelPart.Polygon[] sourcePolygons, ModelPart.Polygon[] snapPolygons, ModelPart.Vertex[][] snapVertices,
			ModelPart.Vertex[] snapVertsFlat, float[] snapNormX, float[] snapNormY, float[] snapNormZ) {
		this.x0 = x0;
		this.y0 = y0;
		this.z0 = z0;
		this.dx = dx;
		this.dy = dy;
		this.dz = dz;
		this.faceCount = faceCount;
		this.axisMask = axisMask;
		this.canonicalKind = canonicalKind;
		this.cornerPacks = cornerPacks;
		this.normalCodes = normalCodes;
		this.uvs = uvs;
		this.packedUvs = packedUvs;
		this.sourcePolygons = sourcePolygons;
		this.snapPolygons = snapPolygons;
		this.snapVertices = snapVertices;
		this.snapVertsFlat = snapVertsFlat;
		this.snapNormX = snapNormX;
		this.snapNormY = snapNormY;
		this.snapNormZ = snapNormZ;
	}

	/**
	 * Attempts to compile {@code polygons} into a flat axis-aligned box representation.
	 * Returns {@code null} if any polygon is malformed, non-axis-aligned, or uses coordinates
	 * outside the cube's 8 corners (in which case {@link FastCuboidWriter} falls back cleanly).
	 */
	public static CompiledCuboid compile(ModelPart.Polygon[] polygons) {
		if (polygons == null) {
			return null;
		}
		int n = polygons.length;
		if (n == 0 || n > 6) {
			return null;
		}
		float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY, minZ = Float.POSITIVE_INFINITY;
		float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;
		for (int f = 0; f < n; f++) {
			ModelPart.Polygon p = polygons[f];
			if (p == null || p.normal() == null) {
				return null;
			}
			ModelPart.Vertex[] verts = p.vertices();
			if (verts == null || verts.length != 4) {
				return null;
			}
			for (int c = 0; c < 4; c++) {
				ModelPart.Vertex v = verts[c];
				if (v == null) {
					return null;
				}
				float vx = v.worldX(), vy = v.worldY(), vz = v.worldZ();
				if (!Float.isFinite(vx + vy + vz)) {
					return null;
				}
				if (vx < minX) minX = vx;
				if (vx > maxX) maxX = vx;
				if (vy < minY) minY = vy;
				if (vy > maxY) maxY = vy;
				if (vz < minZ) minZ = vz;
				if (vz > maxZ) maxZ = vz;
			}
		}
		float dx = maxX - minX;
		float dy = maxY - minY;
		float dz = maxZ - minZ;
		// Verify exact float addition reconstruction for the upper bounds.
		if (floatToRawIntBits(minX + dx) != floatToRawIntBits(maxX)
				|| floatToRawIntBits(minY + dy) != floatToRawIntBits(maxY)
				|| floatToRawIntBits(minZ + dz) != floatToRawIntBits(maxZ)) {
			return null;
		}
		int x0Bits = floatToRawIntBits(minX), x1Bits = floatToRawIntBits(maxX);
		int y0Bits = floatToRawIntBits(minY), y1Bits = floatToRawIntBits(maxY);
		int z0Bits = floatToRawIntBits(minZ), z1Bits = floatToRawIntBits(maxZ);

		int[] cornerPacks = new int[n];
		byte[] normalCodes = new byte[n];
		float[] uvs = new float[n * 8];
		long[] packedUvs = new long[n * 4];
		ModelPart.Vertex[][] snapVertices = new ModelPart.Vertex[n][];
		ModelPart.Vertex[] snapVertsFlat = new ModelPart.Vertex[n * 4];
		float[] snapNormX = new float[n];
		float[] snapNormY = new float[n];
		float[] snapNormZ = new float[n];
		int axisMask = 0;

		for (int f = 0; f < n; f++) {
			ModelPart.Polygon p = polygons[f];
			Vector3fc pn = p.normal();
			int nc = axisNormalCode(pn);
			if (nc < 0) {
				return null;
			}
			normalCodes[f] = (byte) nc;
			axisMask |= 1 << (nc >>> 1);

			ModelPart.Vertex[] verts = p.vertices();
			snapVertices[f] = verts;
			snapNormX[f] = pn.x();
			snapNormY[f] = pn.y();
			snapNormZ[f] = pn.z();
			int pack = 0;
			int uvOff = f * 8;
			int puvOff = f * 4;
			for (int c = 0; c < 4; c++) {
				ModelPart.Vertex v = verts[c];
				snapVertsFlat[puvOff + c] = v;
				int bx = matchBound(floatToRawIntBits(v.worldX()), x0Bits, x1Bits);
				int by = matchBound(floatToRawIntBits(v.worldY()), y0Bits, y1Bits);
				int bz = matchBound(floatToRawIntBits(v.worldZ()), z0Bits, z1Bits);
				if ((bx | by | bz) < 0) {
					return null;
				}
				int corner = bx | (by << 1) | (bz << 2);
				pack |= corner << (c * 4);
				float u = v.u();
				float vv = v.v();
				uvs[uvOff + c * 2] = u;
				uvs[uvOff + c * 2 + 1] = vv;
				packedUvs[puvOff + c] = (floatToRawIntBits(u) & 0xFFFFFFFFL) | ((long) floatToRawIntBits(vv) << 32);
			}
			cornerPacks[f] = pack;
		}
		byte canonicalKind = detectCanonicalKind(n, cornerPacks, normalCodes);
		return new CompiledCuboid(minX, minY, minZ, dx, dy, dz, n, axisMask, canonicalKind, cornerPacks, normalCodes, uvs, packedUvs,
			polygons, polygons.clone(), snapVertices, snapVertsFlat, snapNormX, snapNormY, snapNormZ);
	}

	private static byte detectCanonicalKind(int n, int[] cornerPacks, byte[] normalCodes) {
		if (n != 6) {
			return CANONICAL_NONE;
		}
		// Standard vanilla ModelPart.Cube face order: DOWN, UP, WEST, NORTH, EAST, SOUTH.
		if (cornerPacks[0] == 0x1045 && cornerPacks[1] == 0x7623 && cornerPacks[2] == 0x2640
				&& cornerPacks[3] == 0x3201 && cornerPacks[4] == 0x7315 && cornerPacks[5] == 0x6754
				&& normalCodes[0] == NEG_Y && normalCodes[1] == POS_Y && normalCodes[2] == NEG_X
				&& normalCodes[3] == NEG_Z && normalCodes[4] == POS_X && normalCodes[5] == POS_Z) {
			return CANONICAL_UNMIRRORED_6;
		}
		if (cornerPacks[0] == 0x4510 && cornerPacks[1] == 0x2376 && cornerPacks[2] == 0x1573
				&& cornerPacks[3] == 0x0132 && cornerPacks[4] == 0x4026 && cornerPacks[5] == 0x5467
				&& normalCodes[0] == NEG_Y && normalCodes[1] == POS_Y && normalCodes[2] == POS_X
				&& normalCodes[3] == NEG_Z && normalCodes[4] == NEG_X && normalCodes[5] == POS_Z) {
			return CANONICAL_MIRRORED_6;
		}
		return CANONICAL_NONE;
	}

	/**
	 * Render-thread validation helper: inside a vanilla {@code ModelFeatureRenderer} scope
	 * ({@code frameId != 0}), validates every cube once per frame and reuses the proof across
	 * repeated submissions of shared vanilla models (e.g. 40 pigs / 32 chests) while confirming
	 * the polygon array reference is unchanged. External and modded callers pass {@code frameId == 0}
	 * and always run full validation.
	 */
	boolean matchesFast(ModelPart.Polygon[] polygons, long frameId) {
		if (frameId != 0L && polygons == sourcePolygons && validatedFrame == frameId) {
			return true;
		}
		if (!matches(polygons)) {
			return false;
		}
		if (frameId != 0L && polygons == sourcePolygons) {
			validatedFrame = frameId;
		}
		return true;
	}

	boolean matches(ModelPart.Polygon[] polygons) {
		ModelPart.Polygon[] snap = snapPolygons;
		if (polygons == null || polygons.length != snap.length) {
			return false;
		}
		ModelPart.Vertex[] flat = snapVertsFlat;
		for (int i = 0, vOff = 0; i < snap.length; i++, vOff += 4) {
			ModelPart.Polygon p = polygons[i];
			if (p != snap[i]) {
				return false;
			}
			ModelPart.Vertex[] verts = p.vertices();
			if (verts != snapVertices[i]
					|| verts[0] != flat[vOff]
					|| verts[1] != flat[vOff + 1]
					|| verts[2] != flat[vOff + 2]
					|| verts[3] != flat[vOff + 3]) {
				return false;
			}
			Vector3fc pn = p.normal();
			if (pn == null || pn.x() != snapNormX[i] || pn.y() != snapNormY[i] || pn.z() != snapNormZ[i]) {
				return false;
			}
		}
		return true;
	}

	private static int matchBound(int bits, int b0, int b1) {
		if (bits == b0) return 0;
		if (bits == b1) return 1;
		return -1;
	}

	private static int axisNormalCode(Vector3fc n) {
		float x = n.x(), y = n.y(), z = n.z();
		if (y == 0.0f && z == 0.0f) {
			if (x == 1.0f) return POS_X;
			if (x == -1.0f) return NEG_X;
		} else if (x == 0.0f && z == 0.0f) {
			if (y == 1.0f) return POS_Y;
			if (y == -1.0f) return NEG_Y;
		} else if (x == 0.0f && y == 0.0f) {
			if (z == 1.0f) return POS_Z;
			if (z == -1.0f) return NEG_Z;
		}
		return -1;
	}
}
