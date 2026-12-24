package com.ephemera.render.instancing;

import com.ephemera.engine.common.GameNames;
import com.ephemera.core.render.InstanceRecordLayout;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.geom.ModelPart;
import org.joml.Matrix4f;
import org.joml.Matrix3f;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

import static org.joml.Math.cosFromSin;
import static org.joml.Math.fma;
import static org.joml.Math.invsqrt;
import static org.joml.Math.sin;
import org.lwjgl.system.MemoryUtil;

/**
 * Writes one instance record (see {@link InstanceRecordLayout}) from a model's current pose.
 *
 * <p>Must run right after the submit's single {@code setupAnim(state)}, because models are shared
 * by every entity of a renderer. The traversal mirrors {@code ModelPart.render}: an invisible part
 * hides its whole subtree, {@code skipDraw} hides only the part's own cubes, and each child reads its
 * parent's affine and normal bases from the preceding depth. Render thread only.
 */
public final class ModelPoseCapture {
	// Column-major 3x4 affine + 3x3 normal + trusted flag. Level zero is the submit pose.
	private static final int STRIDE = 22;
	private static float[] stack = new float[STRIDE * 32];
	// Per-depth cached packed normal ints: [n0, n1, n2, validFlag].
	private static int[] packedNormals = new int[32 * 4];
	private static final VarHandle TRUSTED;

	static {
		try {
			TRUSTED = MethodHandles.privateLookupIn(PoseStack.Pose.class, MethodHandles.lookup())
				.findVarHandle(PoseStack.Pose.class, GameNames.member("trustedNormals"), boolean.class);
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	private ModelPoseCapture() {}

	/**
	 * @param uv {@code (u0, u1 - u0, v0, v1 - v0)}; identity is {@code (0, 1, 0, 1)}
	 */
	public static void write(ModelGeometry geometry, PoseStack.Pose submitPose, long address,
			int color, int light, int overlay, float[] uv) {
		writeHeader(address, color, light, overlay, uv);
		float[] m = stack;
		int[] pn = packedNormals;
		seed(m, submitPose);
		pn[3] = 0;
		ModelPart[] parts = geometry.parts;
		int[] drawable = geometry.drawable;
		int[] subtreeEnd = geometry.subtreeEnd;
		int[] depths = geometry.depth;
		int hiddenUntil = -1;
		for (int i = 0, len = parts.length; i < len; i++) {
			int slot = drawable[i];
			ModelPart part = parts[i];
			if (i < hiddenUntil || !part.visible) {
				if (i >= hiddenUntil) hiddenUntil = subtreeEnd[i];
				if (slot >= 0) writeHidden(address, slot);
				continue;
			}
			boolean isLeaf = subtreeEnd[i] == i + 1;
			if (slot < 0 && isLeaf) continue;
			int parentDepth = depths[i];
			int p = parentDepth * STRIDE;
			if (isLeaf) {
				if (part.skipDraw) {
					writeHidden(address, slot);
					continue;
				}
				float sx = part.xScale, sy = part.yScale, sz = part.zScale;
				if (sx == 1.0f && sy == 1.0f && sz == 1.0f) {
					float rx = part.xRot, ry = part.yRot, rz = part.zRot;
					if (rx == 0.0f && ry == 0.0f && rz == 0.0f) {
						writeLeafIdentity(address, slot, m, p, pn, parentDepth << 2,
							part.x * (1.0f / 16.0f), part.y * (1.0f / 16.0f), part.z * (1.0f / 16.0f));
						continue;
					}
					if (ry == 0.0f && rz == 0.0f) {
						writeLeafRotX(address, slot, m, p,
							part.x * (1.0f / 16.0f), part.y * (1.0f / 16.0f), part.z * (1.0f / 16.0f), rx);
						continue;
					}
				}
			}
			int childDepth = parentDepth + 1;
			int d = childDepth * STRIDE;
			if (d + STRIDE > m.length) {
				stack = m = java.util.Arrays.copyOf(m, m.length * 2);
				packedNormals = pn = java.util.Arrays.copyOf(pn, (m.length / STRIDE) * 4);
			}
			int cpn = childDepth << 2;
			if (cpn + 4 > pn.length) {
				packedNormals = pn = java.util.Arrays.copyOf(pn, Math.max(pn.length * 2, cpn + 4));
			}
			float rx = part.xRot, ry = part.yRot, rz = part.zRot;
			float sx = part.xScale, sy = part.yScale, sz = part.zScale;
			if (rx == 0.0f && ry == 0.0f && rz == 0.0f && sx == 1.0f && sy == 1.0f && sz == 1.0f) {
				transformTranslateOnly(m, p, d, part.x * (1.0f / 16.0f), part.y * (1.0f / 16.0f), part.z * (1.0f / 16.0f));
				int ppn = parentDepth << 2;
				if (pn[ppn + 3] != 0) {
					pn[cpn] = pn[ppn];
					pn[cpn + 1] = pn[ppn + 1];
					pn[cpn + 2] = pn[ppn + 2];
					pn[cpn + 3] = 1;
				} else {
					pn[cpn + 3] = 0;
				}
			} else {
				transform(m, d, part);
				pn[cpn + 3] = 0;
			}
			if (slot >= 0) {
				if (part.skipDraw) writeHidden(address, slot);
				else writePartCached(address, slot, m, d, pn, cpn);
			}
		}
	}

	private static void transformTranslateOnly(float[] m, int p, int d, float x, float y, float z) {
		System.arraycopy(m, p, m, d, STRIDE);
		m[d + 9] = fma(m[p], x, fma(m[p + 3], y, fma(m[p + 6], z, m[p + 9])));
		m[d + 10] = fma(m[p + 1], x, fma(m[p + 4], y, fma(m[p + 7], z, m[p + 10])));
		m[d + 11] = fma(m[p + 2], x, fma(m[p + 5], y, fma(m[p + 8], z, m[p + 11])));
	}

	private static void ensurePackedNormals(float[] m, int base, int[] pn, int pni) {
		if (pn[pni + 3] != 0) return;
		boolean untrusted = m[base + 21] == 0.0f;
		for (int r = 0; r < 3; r++) {
			int n = base + 12 + 3 * r;
			float nx = m[n], ny = m[n + 1], nz = m[n + 2];
			if (untrusted) {
				float inv = invsqrt(fma(nx, nx, fma(ny, ny, nz * nz)));
				nx *= inv; ny *= inv; nz *= inv;
			}
			pn[pni + r] = InstanceRecordLayout.packNormal(nx, ny, nz);
		}
		pn[pni + 3] = 1;
	}

	/** Zero-stack direct writer for an unrotated, unscaled leaf part. */
	private static void writeLeafIdentity(long address, int slot, float[] m, int p, int[] pn, int pni,
			float x, float y, float z) {
		ensurePackedNormals(m, p, pn, pni);
		long a = address + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES;
		float m0 = m[p], m3 = m[p + 3], m6 = m[p + 6];
		MemoryUtil.memPutFloat(a, m0);
		MemoryUtil.memPutFloat(a + 4, m3);
		MemoryUtil.memPutFloat(a + 8, m6);
		MemoryUtil.memPutFloat(a + 12, fma(m0, x, fma(m3, y, fma(m6, z, m[p + 9]))));
		float m1 = m[p + 1], m4 = m[p + 4], m7 = m[p + 7];
		MemoryUtil.memPutFloat(a + 16, m1);
		MemoryUtil.memPutFloat(a + 20, m4);
		MemoryUtil.memPutFloat(a + 24, m7);
		MemoryUtil.memPutFloat(a + 28, fma(m1, x, fma(m4, y, fma(m7, z, m[p + 10]))));
		float m2 = m[p + 2], m5 = m[p + 5], m8 = m[p + 8];
		MemoryUtil.memPutFloat(a + 32, m2);
		MemoryUtil.memPutFloat(a + 36, m5);
		MemoryUtil.memPutFloat(a + 40, m8);
		MemoryUtil.memPutFloat(a + 44, fma(m2, x, fma(m5, y, fma(m8, z, m[p + 11]))));
		MemoryUtil.memPutInt(a + 48, pn[pni]);
		MemoryUtil.memPutInt(a + 52, pn[pni + 1]);
		MemoryUtil.memPutInt(a + 56, pn[pni + 2]);
		MemoryUtil.memPutInt(a + 60, 1);
	}

	/** Zero-stack direct writer for an X-axis-only rotated, unscaled leaf part (walking legs). */
	private static void writeLeafRotX(long address, int slot, float[] m, int p,
			float x, float y, float z, float angle) {
		float half = angle * 0.5f;
		float s = sin(half), c = cosFromSin(s, half);
		float sum = c * c + s * s, cos = c * c - s * s, sin2 = 2.0f * (s * c);
		long a = address + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES;
		boolean untrusted = m[p + 21] == 0.0f;

		float p0 = m[p], p3 = m[p + 3], p6 = m[p + 6];
		MemoryUtil.memPutFloat(a, p0 * sum);
		MemoryUtil.memPutFloat(a + 4, p3 * cos + p6 * sin2);
		MemoryUtil.memPutFloat(a + 8, p6 * cos - p3 * sin2);
		MemoryUtil.memPutFloat(a + 12, fma(p0, x, fma(p3, y, fma(p6, z, m[p + 9]))));

		float p1 = m[p + 1], p4 = m[p + 4], p7 = m[p + 7];
		MemoryUtil.memPutFloat(a + 16, p1 * sum);
		MemoryUtil.memPutFloat(a + 20, p4 * cos + p7 * sin2);
		MemoryUtil.memPutFloat(a + 24, p7 * cos - p4 * sin2);
		MemoryUtil.memPutFloat(a + 28, fma(p1, x, fma(p4, y, fma(p7, z, m[p + 10]))));

		float p2 = m[p + 2], p5 = m[p + 5], p8 = m[p + 8];
		MemoryUtil.memPutFloat(a + 32, p2 * sum);
		MemoryUtil.memPutFloat(a + 36, p5 * cos + p8 * sin2);
		MemoryUtil.memPutFloat(a + 40, p8 * cos - p5 * sin2);
		MemoryUtil.memPutFloat(a + 44, fma(p2, x, fma(p5, y, fma(p8, z, m[p + 11]))));

		// Normal columns 0 (fixed * sum), 1 (u*cos + v*sin2), 2 (v*cos - u*sin2)
		float n0x = m[p + 12] * sum, n0y = m[p + 13] * sum, n0z = m[p + 14] * sum;
		float u0 = m[p + 15], v0 = m[p + 18];
		float u1 = m[p + 16], v1 = m[p + 19];
		float u2 = m[p + 17], v2 = m[p + 20];
		float n1x = u0 * cos + v0 * sin2, n1y = u1 * cos + v1 * sin2, n1z = u2 * cos + v2 * sin2;
		float n2x = v0 * cos - u0 * sin2, n2y = v1 * cos - u1 * sin2, n2z = v2 * cos - u2 * sin2;
		if (untrusted) {
			float inv0 = invsqrt(fma(n0x, n0x, fma(n0y, n0y, n0z * n0z)));
			n0x *= inv0; n0y *= inv0; n0z *= inv0;
			float inv1 = invsqrt(fma(n1x, n1x, fma(n1y, n1y, n1z * n1z)));
			n1x *= inv1; n1y *= inv1; n1z *= inv1;
			float inv2 = invsqrt(fma(n2x, n2x, fma(n2y, n2y, n2z * n2z)));
			n2x *= inv2; n2y *= inv2; n2z *= inv2;
		}
		MemoryUtil.memPutInt(a + 48, InstanceRecordLayout.packNormal(n0x, n0y, n0z));
		MemoryUtil.memPutInt(a + 52, InstanceRecordLayout.packNormal(n1x, n1y, n1z));
		MemoryUtil.memPutInt(a + 56, InstanceRecordLayout.packNormal(n2x, n2y, n2z));
		MemoryUtil.memPutInt(a + 60, 1);
	}

	private static void writePartCached(long address, int slot, float[] m, int d, int[] pn, int pni) {
		ensurePackedNormals(m, d, pn, pni);
		long a = address + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES;
		MemoryUtil.memPutFloat(a, m[d]);
		MemoryUtil.memPutFloat(a + 4, m[d + 3]);
		MemoryUtil.memPutFloat(a + 8, m[d + 6]);
		MemoryUtil.memPutFloat(a + 12, m[d + 9]);
		MemoryUtil.memPutFloat(a + 16, m[d + 1]);
		MemoryUtil.memPutFloat(a + 20, m[d + 4]);
		MemoryUtil.memPutFloat(a + 24, m[d + 7]);
		MemoryUtil.memPutFloat(a + 28, m[d + 10]);
		MemoryUtil.memPutFloat(a + 32, m[d + 2]);
		MemoryUtil.memPutFloat(a + 36, m[d + 5]);
		MemoryUtil.memPutFloat(a + 40, m[d + 8]);
		MemoryUtil.memPutFloat(a + 44, m[d + 11]);
		MemoryUtil.memPutInt(a + 48, pn[pni]);
		MemoryUtil.memPutInt(a + 52, pn[pni + 1]);
		MemoryUtil.memPutInt(a + 56, pn[pni + 2]);
		MemoryUtil.memPutInt(a + 60, 1);
	}

	/** Everything but the poses of the parts. */
	static void writeHeader(long address, int color, int light, int overlay, float[] uv) {
		MemoryUtil.memPutInt(address, color);
		MemoryUtil.memPutInt(address + 4, light);
		MemoryUtil.memPutInt(address + 8, overlay);
		MemoryUtil.memPutInt(address + 12, 0);
		writeUv(address, uv);
	}

	static void writeUv(long address, float[] uv) {
		MemoryUtil.memPutFloat(address + 16, uv[0]);
		MemoryUtil.memPutFloat(address + 20, uv[1]);
		MemoryUtil.memPutFloat(address + 24, uv[2]);
		MemoryUtil.memPutFloat(address + 28, uv[3]);
	}

	private static void seed(float[] m, PoseStack.Pose submit) {
		Matrix4f p = submit.pose();
		Matrix3f n = submit.normal();
		m[0] = p.m00(); m[1] = p.m01(); m[2] = p.m02();
		m[3] = p.m10(); m[4] = p.m11(); m[5] = p.m12();
		m[6] = p.m20(); m[7] = p.m21(); m[8] = p.m22();
		m[9] = p.m30(); m[10] = p.m31(); m[11] = p.m32();
		m[12] = n.m00(); m[13] = n.m01(); m[14] = n.m02();
		m[15] = n.m10(); m[16] = n.m11(); m[17] = n.m12();
		m[18] = n.m20(); m[19] = n.m21(); m[20] = n.m22();
		m[21] = (boolean) TRUSTED.get(submit) ? 1 : 0;
	}

	private static void transform(float[] m, int d, ModelPart part) {
		int p = d - STRIDE;
		float x = part.x / 16, y = part.y / 16, z = part.z / 16;
		float rx = part.xRot, ry = part.yRot, rz = part.zRot;
		if (rx == 0 && ry == 0 && rz == 0) {
			System.arraycopy(m, p, m, d, STRIDE);
		} else {
			rotate(m, p, d, rx, ry, rz);
			m[d + 21] = m[p + 21];
		}
		for (int r = 0; r < 3; r++) {
			int i = p + r;
			m[d + 9 + r] = fma(m[i], x, fma(m[i + 3], y, fma(m[i + 6], z, m[i + 9])));
		}
		float sx = part.xScale, sy = part.yScale, sz = part.zScale;
		if (sx == 1 && sy == 1 && sz == 1) return;
		scale(m, d, sx, sy, sz);
		// Pose.scale post-multiplies the existing inverse transpose. Equal magnitudes
		// only change signs. Anisotropy requires normalization on output, not at each depth.
		if (Math.abs(sx) == Math.abs(sy) && Math.abs(sy) == Math.abs(sz)) {
			if (sx < 0 || sy < 0 || sz < 0) scale(m, d + 12, Math.signum(sx), Math.signum(sy), Math.signum(sz));
		} else {
			scale(m, d + 12, 1 / sx, 1 / sy, 1 / sz);
			m[d + 21] = 0;
		}
	}

	private static void scale(float[] m, int d, float x, float y, float z) {
		for (int i = d; i < d + 3; i++) {
			m[i] *= x;
			m[i + 3] *= y;
			m[i + 6] *= z;
		}
	}

	private static void rotate(float[] m, int p, int d, float rx, float ry, float rz) {
		// Match JOML's half-angle rounding, including the nominally unchanged column.
		if (ry == 0 && rz == 0) {
			axis(m, p, d, 0, 3, 6, rx);
		} else if (rx == 0 && rz == 0) {
			axis(m, p, d, 3, 6, 0, ry);
		} else if (rx == 0 && ry == 0) {
			axis(m, p, d, 6, 0, 3, rz);
		} else {
			float sx = sin(rx * 0.5f), cx = cosFromSin(sx, rx * 0.5f);
			float sy = sin(ry * 0.5f), cy = cosFromSin(sy, ry * 0.5f);
			float sz = sin(rz * 0.5f), cz = cosFromSin(sz, rz * 0.5f);
			float w = cx * (cy * cz) + sx * (sy * sz);
			float x = sx * (cy * cz) - cx * (sy * sz);
			float y = cx * (sy * cz) + sx * (cy * sz);
			float z = cx * (cy * sz) - sx * (sy * cz);
			float ww = w * w, xx = x * x, yy = y * y, zz = z * z;
			float xy = 2 * (x * y), yz = 2 * (y * z), xz = 2 * (x * z);
			float xw = 2 * (x * w), yw = 2 * (y * w), zw = 2 * (z * w);
			float a = ww + xx - zz - yy, b = xy + zw, c = xz - yw;
			float e = xy - zw, f = yy - zz + ww - xx, g = yz + xw;
			float h = yw + xz, j = yz - xw, k = zz - yy - xx + ww;
			for (int base = 0; base <= 12; base += 12) {
				for (int i = base; i < base + 3; i++) {
					float u = m[p + i], v = m[p + i + 3], r = m[p + i + 6];
					m[d + i] = u * a + v * b + r * c;
					m[d + i + 3] = u * e + v * f + r * g;
					m[d + i + 6] = u * h + v * j + r * k;
				}
			}
		}
	}

	private static void axis(float[] m, int p, int d, int fixed, int a, int b, float angle) {
		float half = angle * 0.5f;
		float s = sin(half), c = cosFromSin(s, half);
		float sum = c * c + s * s, cos = c * c - s * s, sin = 2 * (s * c);
		for (int base = 0; base <= 12; base += 12) {
			for (int i = base; i < base + 3; i++) {
				float u = m[p + i + a], v = m[p + i + b];
				m[d + i + fixed] = m[p + i + fixed] * sum;
				m[d + i + a] = u * cos + v * sin;
				m[d + i + b] = v * cos - u * sin;
			}
		}
	}

	private static void writePart(long address, int slot, float[] m, int d) {
		long a = address + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES;
		for (int r = 0; r < 3; r++) {
			int i = d + r;
			long row = a + 16L * r;
			MemoryUtil.memPutFloat(row, m[i]);
			MemoryUtil.memPutFloat(row + 4, m[i + 3]);
			MemoryUtil.memPutFloat(row + 8, m[i + 6]);
			MemoryUtil.memPutFloat(row + 12, m[i + 9]);
			int n = d + 12 + 3 * r;
			float x = m[n], y = m[n + 1], z = m[n + 2];
			if (m[d + 21] == 0) {
				float inv = invsqrt(fma(x, x, fma(y, y, z * z)));
				x *= inv; y *= inv; z *= inv;
			}
			MemoryUtil.memPutInt(a + 48 + 4L * r, InstanceRecordLayout.packNormal(x, y, z));
		}
		MemoryUtil.memPutInt(a + 60, 1);
	}

	private static void writeHidden(long address, int slot) {
		long a = address + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES;
		MemoryUtil.memSet(a, 0, InstanceRecordLayout.TEXELS_PER_PART * InstanceRecordLayout.TEXEL_BYTES);
	}
}
