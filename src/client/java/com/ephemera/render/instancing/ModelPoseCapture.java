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
		seed(m, submitPose);
		int hiddenUntil = -1;
		for (int i = 0; i < geometry.parts.length; i++) {
			int slot = geometry.drawable[i];
			ModelPart part = geometry.parts[i];
			if (i < hiddenUntil || !part.visible) {
				if (i >= hiddenUntil) hiddenUntil = geometry.subtreeEnd[i];
				if (slot >= 0) writeHidden(address, slot);
				continue;
			}
			if (slot < 0 && geometry.subtreeEnd[i] == i + 1) continue;
			int d = (geometry.depth[i] + 1) * STRIDE;
			if (d >= m.length) stack = m = java.util.Arrays.copyOf(m, m.length * 2);
			transform(m, d, part);
			if (slot >= 0) {
				if (part.skipDraw) writeHidden(address, slot);
				else writePart(address, slot, m, d);
			}
		}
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
