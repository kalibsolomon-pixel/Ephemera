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
	// Per-depth flag: true when m[d..d+8] and m[d+12..d+20] are bit-identical and trusted.
	private static boolean[] sameNormal = new boolean[32];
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

	private static final float[] IDENTITY_UV = {0.0f, 1.0f, 0.0f, 1.0f};

	private ModelPoseCapture() {}

	/** Returns vanilla {@code PoseStack.Pose#trustedNormals}. */
	public static boolean isPoseTrusted(PoseStack.Pose submitPose) {
		return (boolean) TRUSTED.get(submitPose);
	}

	/**
	 * Direct 96-byte (6-texel) writer for single-part instanced items (no {@code ModelPart} tree).
	 * Produces identical affine row-major 3x4 and packed normal 3x3 layout as part 0 of {@link #write}.
	 */
	public static void writeSinglePose(PoseStack.Pose submitPose, long address, int color, int light, int overlay) {
		writeHeader(address, color, light, overlay, IDENTITY_UV);
		Matrix4f p = submitPose.pose();
		long a = address + (long) InstanceRecordLayout.partTexel(0) * InstanceRecordLayout.TEXEL_BYTES;
		MemoryUtil.memPutFloat(a, p.m00());
		MemoryUtil.memPutFloat(a + 4, p.m10());
		MemoryUtil.memPutFloat(a + 8, p.m20());
		MemoryUtil.memPutFloat(a + 12, p.m30());
		MemoryUtil.memPutFloat(a + 16, p.m01());
		MemoryUtil.memPutFloat(a + 20, p.m11());
		MemoryUtil.memPutFloat(a + 24, p.m21());
		MemoryUtil.memPutFloat(a + 28, p.m31());
		MemoryUtil.memPutFloat(a + 32, p.m02());
		MemoryUtil.memPutFloat(a + 36, p.m12());
		MemoryUtil.memPutFloat(a + 40, p.m22());
		MemoryUtil.memPutFloat(a + 44, p.m32());
		Matrix3f n = submitPose.normal();
		boolean untrusted = !(boolean) TRUSTED.get(submitPose);
		float n0x = n.m00(), n0y = n.m01(), n0z = n.m02();
		float n1x = n.m10(), n1y = n.m11(), n1z = n.m12();
		float n2x = n.m20(), n2y = n.m21(), n2z = n.m22();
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

	/**
	 * @param uv {@code (u0, u1 - u0, v0, v1 - v0)}; identity is {@code (0, 1, 0, 1)}
	 */
	public static void write(ModelGeometry geometry, PoseStack.Pose submitPose, long address,
			int color, int light, int overlay, float[] uv) {
		writeInternal(geometry, submitPose, address, color, light, overlay, uv, null, 0L, null);
	}

	/**
	 * Exact-value humanoid pose-sharing variant of {@link #write}: copies already-computed 64-byte
	 * limb records from {@code share} whenever submit pose, {@code root} transform, and limb
	 * transform bits all match bit-for-bit, and records newly computed visible limbs for subsequent
	 * armor layers of the same entity.
	 */
	static void writeWithShare(ModelGeometry geometry, PoseStack.Pose submitPose, long address,
			int color, int light, int overlay, float[] uv, InstanceStaging dstData, long dstRecordOffset,
			HumanoidPoseShare.Entry share) {
		writeInternal(geometry, submitPose, address, color, light, overlay, uv, dstData, dstRecordOffset, share);
	}

	private static void writeInternal(ModelGeometry geometry, PoseStack.Pose submitPose, long address,
			int color, int light, int overlay, float[] uv, InstanceStaging dstData, long dstRecordOffset,
			HumanoidPoseShare.Entry share) {
		writeHeader(address, color, light, overlay, uv);
		float[] m = stack;
		boolean[] sn = sameNormal;
		int[] pn = packedNormals;
		sn[0] = seed(m, submitPose);
		pn[3] = 0;
		ModelPart[] parts = geometry.parts;
		int[] drawable = geometry.drawable;
		int[] subtreeEnd = geometry.subtreeEnd;
		int[] depths = geometry.depth;
		byte[] semantic = share != null && geometry.hasSemanticLimbs ? geometry.semanticPart : null;
		boolean shareRootMatched = false;
		boolean recordDonor = false;
		if (semantic != null && parts.length > 0 && parts[0].visible) {
			if (share.presentMask == 0) {
				share.captureRoot(parts[0]);
				shareRootMatched = true;
				recordDonor = true;
			} else {
				shareRootMatched = share.matchesRoot(parts[0]);
				recordDonor = shareRootMatched;
			}
		}
		boolean headMatchesDonor = false;
		int headSubtreeEnd = -1;
		for (int i = 0, len = parts.length; i < len; i++) {
			if (headSubtreeEnd >= 0 && i >= headSubtreeEnd) {
				headMatchesDonor = false;
				headSubtreeEnd = -1;
			}
			int slot = drawable[i];
			ModelPart part = parts[i];
			if (!part.visible) {
				int end = subtreeEnd[i];
				if (slot >= 0) writeHidden(address, slot);
				for (int j = i + 1; j < end; j++) {
					int s = drawable[j];
					if (s >= 0) writeHidden(address, s);
				}
				i = end - 1;
				continue;
			}
			boolean isLeaf = subtreeEnd[i] == i + 1;
			if (slot < 0 && isLeaf) continue;
			int sem = semantic != null ? semantic[i] : -1;
			if (shareRootMatched && sem == 1 && !isLeaf && share.matchesPart(1, part)) {
				int end = subtreeEnd[i];
				if (canCopyHeadSubtree(parts, drawable, subtreeEnd, semantic, i, end, share)) {
					if (slot >= 0) {
						if (part.skipDraw) {
							writeHidden(address, slot);
						} else {
							MemoryUtil.memCopy(share.donorAddress(1),
								address + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES, 64L);
						}
					}
					for (int j = i + 1; j < end; j++) {
						ModelPart child = parts[j];
						int cSlot = drawable[j];
						if (!child.visible) {
							int cEnd = subtreeEnd[j];
							if (cSlot >= 0) writeHidden(address, cSlot);
							for (int k = j + 1; k < cEnd; k++) {
								int s = drawable[k];
								if (s >= 0) writeHidden(address, s);
							}
							j = cEnd - 1;
							continue;
						}
						if (cSlot >= 0) {
							if (child.skipDraw) {
								writeHidden(address, cSlot);
							} else {
								MemoryUtil.memCopy(share.donorAddress(2),
									address + (long) InstanceRecordLayout.partTexel(cSlot) * InstanceRecordLayout.TEXEL_BYTES, 64L);
							}
						}
					}
					i = end - 1;
					continue;
				}
			}
			int parentDepth = depths[i];
			int p = parentDepth * STRIDE;
			boolean parentSame = sn[parentDepth];
			if (isLeaf) {
				if (part.skipDraw) {
					writeHidden(address, slot);
					continue;
				}
				if (shareRootMatched && sem >= 1 && sem != 2 && share.matchesPart(sem, part)) {
					MemoryUtil.memCopy(share.donorAddress(sem),
						address + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES, 64L);
					continue;
				}
				float sx = part.xScale, sy = part.yScale, sz = part.zScale;
				if (sx == 1.0f && sy == 1.0f && sz == 1.0f) {
					float rx = part.xRot, ry = part.yRot, rz = part.zRot;
					if (rx == 0.0f && ry == 0.0f && rz == 0.0f) {
						writeLeafIdentity(address, slot, m, p, pn, parentDepth << 2,
							part.x * (1.0f / 16.0f), part.y * (1.0f / 16.0f), part.z * (1.0f / 16.0f));
						if (recordDonor && sem >= 1 && (share.presentMask & (1 << sem)) == 0
								&& (sem != 2 || headMatchesDonor)) {
							share.recordPart(sem, part, dstData,
								dstRecordOffset + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES);
						}
						continue;
					}
					if (ry == 0.0f && rz == 0.0f) {
						writeLeafRotX(address, slot, m, p, parentSame,
							part.x * (1.0f / 16.0f), part.y * (1.0f / 16.0f), part.z * (1.0f / 16.0f), rx);
						if (recordDonor && sem >= 1 && (share.presentMask & (1 << sem)) == 0
								&& (sem != 2 || headMatchesDonor)) {
							share.recordPart(sem, part, dstData,
								dstRecordOffset + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES);
						}
						continue;
					}
					if (ry == 0.0f && rx != 0.0f) {
						writeLeafRotXZ(address, slot, m, p, parentSame,
							part.x * (1.0f / 16.0f), part.y * (1.0f / 16.0f), part.z * (1.0f / 16.0f), rx, rz);
						if (recordDonor && sem >= 1 && (share.presentMask & (1 << sem)) == 0
								&& (sem != 2 || headMatchesDonor)) {
							share.recordPart(sem, part, dstData,
								dstRecordOffset + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES);
						}
						continue;
					}
				}
			}
			int childDepth = parentDepth + 1;
			int d = childDepth * STRIDE;
			if (d + STRIDE > m.length) {
				stack = m = java.util.Arrays.copyOf(m, m.length * 2);
				int capDepth = m.length / STRIDE;
				sameNormal = sn = java.util.Arrays.copyOf(sn, capDepth);
				packedNormals = pn = java.util.Arrays.copyOf(pn, capDepth * 4);
			}
			if (childDepth >= sn.length) {
				sameNormal = sn = java.util.Arrays.copyOf(sn, Math.max(sn.length * 2, childDepth + 1));
			}
			int cpn = childDepth << 2;
			if (cpn + 4 > pn.length) {
				packedNormals = pn = java.util.Arrays.copyOf(pn, Math.max(pn.length * 2, cpn + 4));
			}
			float rx = part.xRot, ry = part.yRot, rz = part.zRot;
			float sx = part.xScale, sy = part.yScale, sz = part.zScale;
			if (rx == 0.0f && ry == 0.0f && rz == 0.0f && sx == 1.0f && sy == 1.0f && sz == 1.0f) {
				transformTranslateOnly(m, p, d, part.x * (1.0f / 16.0f), part.y * (1.0f / 16.0f), part.z * (1.0f / 16.0f));
				sn[childDepth] = parentSame;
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
				sn[childDepth] = transform(m, d, part, parentSame);
				pn[cpn + 3] = 0;
			}
			if (sem == 1 && !isLeaf && shareRootMatched) {
				// Track whether this head subtree matches (or becomes) the donor head so a child
				// hat under a mismatched head can never publish a donor for the original head.
				if (slot >= 0 && !part.skipDraw && recordDonor && (share.presentMask & (1 << 1)) == 0) {
					headMatchesDonor = true;
					headSubtreeEnd = subtreeEnd[i];
				} else if (share.matchesPart(1, part)) {
					headMatchesDonor = true;
					headSubtreeEnd = subtreeEnd[i];
				} else {
					headMatchesDonor = false;
					headSubtreeEnd = -1;
				}
			}
			if (slot >= 0) {
				if (part.skipDraw) {
					writeHidden(address, slot);
				} else {
					writePartCached(address, slot, m, d, pn, cpn);
					if (recordDonor && sem >= 1 && (share.presentMask & (1 << sem)) == 0
							&& (sem != 2 || headMatchesDonor)) {
						share.recordPart(sem, part, dstData,
							dstRecordOffset + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES);
					}
				}
			}
		}
	}

	private static boolean canCopyHeadSubtree(ModelPart[] parts, int[] drawable, int[] subtreeEnd, byte[] semantic,
			int headIdx, int end, HumanoidPoseShare.Entry share) {
		for (int j = headIdx + 1; j < end; j++) {
			ModelPart child = parts[j];
			if (!child.visible) {
				j = subtreeEnd[j] - 1;
				continue;
			}
			boolean cLeaf = subtreeEnd[j] == j + 1;
			int cSlot = drawable[j];
			if (cLeaf && (cSlot < 0 || child.skipDraw)) {
				continue;
			}
			if (!cLeaf || semantic[j] != 2 || !share.matchesPart(2, child)) {
				return false;
			}
		}
		return true;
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
	private static void writeLeafRotX(long address, int slot, float[] m, int p, boolean sameNorm,
			float x, float y, float z, float angle) {
		float half = angle * 0.5f;
		float s = sin(half), c = cosFromSin(s, half);
		float sum = c * c + s * s, cos = c * c - s * s, sin2 = 2.0f * (s * c);
		long a = address + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES;

		float p0 = m[p], p3 = m[p + 3], p6 = m[p + 6];
		float r00 = p0 * sum, r01 = p3 * cos + p6 * sin2, r02 = p6 * cos - p3 * sin2;
		MemoryUtil.memPutFloat(a, r00);
		MemoryUtil.memPutFloat(a + 4, r01);
		MemoryUtil.memPutFloat(a + 8, r02);
		MemoryUtil.memPutFloat(a + 12, fma(p0, x, fma(p3, y, fma(p6, z, m[p + 9]))));

		float p1 = m[p + 1], p4 = m[p + 4], p7 = m[p + 7];
		float r10 = p1 * sum, r11 = p4 * cos + p7 * sin2, r12 = p7 * cos - p4 * sin2;
		MemoryUtil.memPutFloat(a + 16, r10);
		MemoryUtil.memPutFloat(a + 20, r11);
		MemoryUtil.memPutFloat(a + 24, r12);
		MemoryUtil.memPutFloat(a + 28, fma(p1, x, fma(p4, y, fma(p7, z, m[p + 10]))));

		float p2 = m[p + 2], p5 = m[p + 5], p8 = m[p + 8];
		float r20 = p2 * sum, r21 = p5 * cos + p8 * sin2, r22 = p8 * cos - p5 * sin2;
		MemoryUtil.memPutFloat(a + 32, r20);
		MemoryUtil.memPutFloat(a + 36, r21);
		MemoryUtil.memPutFloat(a + 40, r22);
		MemoryUtil.memPutFloat(a + 44, fma(p2, x, fma(p5, y, fma(p8, z, m[p + 11]))));

		if (sameNorm) {
			MemoryUtil.memPutInt(a + 48, InstanceRecordLayout.packNormal(r00, r10, r20));
			MemoryUtil.memPutInt(a + 52, InstanceRecordLayout.packNormal(r01, r11, r21));
			MemoryUtil.memPutInt(a + 56, InstanceRecordLayout.packNormal(r02, r12, r22));
			MemoryUtil.memPutInt(a + 60, 1);
			return;
		}
		boolean untrusted = m[p + 21] == 0.0f;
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

	/** Zero-stack direct writer for an XZ-rotated, unscaled leaf part (armor arms with idle sway + swing). */
	private static void writeLeafRotXZ(long address, int slot, float[] m, int p, boolean sameNorm,
			float tx, float ty, float tz, float rx, float rz) {
		float sx = sin(rx * 0.5f), cx = cosFromSin(sx, rx * 0.5f);
		float sz = sin(rz * 0.5f), cz = cosFromSin(sz, rz * 0.5f);
		float w = cx * cz;
		float x = sx * cz;
		float y = sx * sz;
		float z = cx * sz;
		float ww = w * w, xx = x * x, yy = y * y, zz = z * z;
		float xy = 2 * (x * y), yz = 2 * (y * z), xz = 2 * (x * z);
		float xw = 2 * (x * w), yw = 2 * (y * w), zw = 2 * (z * w);
		float a0 = ww + xx - zz - yy, b0 = xy + zw, c0 = xz - yw;
		float e0 = xy - zw, f0 = yy - zz + ww - xx, g0 = yz + xw;
		float h0 = yw + xz, j0 = yz - xw, k0 = zz - yy - xx + ww;

		long a = address + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES;
		float p0 = m[p], p3 = m[p + 3], p6 = m[p + 6];
		float r00 = p0 * a0 + p3 * b0 + p6 * c0;
		float r01 = p0 * e0 + p3 * f0 + p6 * g0;
		float r02 = p0 * h0 + p3 * j0 + p6 * k0;
		MemoryUtil.memPutFloat(a, r00);
		MemoryUtil.memPutFloat(a + 4, r01);
		MemoryUtil.memPutFloat(a + 8, r02);
		MemoryUtil.memPutFloat(a + 12, fma(p0, tx, fma(p3, ty, fma(p6, tz, m[p + 9]))));

		float p1 = m[p + 1], p4 = m[p + 4], p7 = m[p + 7];
		float r10 = p1 * a0 + p4 * b0 + p7 * c0;
		float r11 = p1 * e0 + p4 * f0 + p7 * g0;
		float r12 = p1 * h0 + p4 * j0 + p7 * k0;
		MemoryUtil.memPutFloat(a + 16, r10);
		MemoryUtil.memPutFloat(a + 20, r11);
		MemoryUtil.memPutFloat(a + 24, r12);
		MemoryUtil.memPutFloat(a + 28, fma(p1, tx, fma(p4, ty, fma(p7, tz, m[p + 10]))));

		float p2 = m[p + 2], p5 = m[p + 5], p8 = m[p + 8];
		float r20 = p2 * a0 + p5 * b0 + p8 * c0;
		float r21 = p2 * e0 + p5 * f0 + p8 * g0;
		float r22 = p2 * h0 + p5 * j0 + p8 * k0;
		MemoryUtil.memPutFloat(a + 32, r20);
		MemoryUtil.memPutFloat(a + 36, r21);
		MemoryUtil.memPutFloat(a + 40, r22);
		MemoryUtil.memPutFloat(a + 44, fma(p2, tx, fma(p5, ty, fma(p8, tz, m[p + 11]))));

		if (sameNorm) {
			MemoryUtil.memPutInt(a + 48, InstanceRecordLayout.packNormal(r00, r10, r20));
			MemoryUtil.memPutInt(a + 52, InstanceRecordLayout.packNormal(r01, r11, r21));
			MemoryUtil.memPutInt(a + 56, InstanceRecordLayout.packNormal(r02, r12, r22));
			MemoryUtil.memPutInt(a + 60, 1);
			return;
		}
		boolean untrusted = m[p + 21] == 0.0f;
		float u0 = m[p + 12], v0 = m[p + 15], w0 = m[p + 18];
		float u1 = m[p + 13], v1 = m[p + 16], w1 = m[p + 19];
		float u2 = m[p + 14], v2 = m[p + 17], w2 = m[p + 20];
		float n0x = u0 * a0 + v0 * b0 + w0 * c0, n0y = u1 * a0 + v1 * b0 + w1 * c0, n0z = u2 * a0 + v2 * b0 + w2 * c0;
		float n1x = u0 * e0 + v0 * f0 + w0 * g0, n1y = u1 * e0 + v1 * f0 + w1 * g0, n1z = u2 * e0 + v2 * f0 + w2 * g0;
		float n2x = u0 * h0 + v0 * j0 + w0 * k0, n2y = u1 * h0 + v1 * j0 + w1 * k0, n2z = u2 * h0 + v2 * j0 + w2 * k0;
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

	private static boolean seed(float[] m, PoseStack.Pose submit) {
		Matrix4f p = submit.pose();
		Matrix3f n = submit.normal();
		float p00 = p.m00(), p01 = p.m01(), p02 = p.m02();
		float p10 = p.m10(), p11 = p.m11(), p12 = p.m12();
		float p20 = p.m20(), p21 = p.m21(), p22 = p.m22();
		m[0] = p00; m[1] = p01; m[2] = p02;
		m[3] = p10; m[4] = p11; m[5] = p12;
		m[6] = p20; m[7] = p21; m[8] = p22;
		m[9] = p.m30(); m[10] = p.m31(); m[11] = p.m32();
		float n00 = n.m00(), n01 = n.m01(), n02 = n.m02();
		float n10 = n.m10(), n11 = n.m11(), n12 = n.m12();
		float n20 = n.m20(), n21 = n.m21(), n22 = n.m22();
		m[12] = n00; m[13] = n01; m[14] = n02;
		m[15] = n10; m[16] = n11; m[17] = n12;
		m[18] = n20; m[19] = n21; m[20] = n22;
		boolean trusted = (boolean) TRUSTED.get(submit);
		m[21] = trusted ? 1 : 0;
		return trusted
			&& Float.floatToRawIntBits(p00) == Float.floatToRawIntBits(n00)
			&& Float.floatToRawIntBits(p01) == Float.floatToRawIntBits(n01)
			&& Float.floatToRawIntBits(p02) == Float.floatToRawIntBits(n02)
			&& Float.floatToRawIntBits(p10) == Float.floatToRawIntBits(n10)
			&& Float.floatToRawIntBits(p11) == Float.floatToRawIntBits(n11)
			&& Float.floatToRawIntBits(p12) == Float.floatToRawIntBits(n12)
			&& Float.floatToRawIntBits(p20) == Float.floatToRawIntBits(n20)
			&& Float.floatToRawIntBits(p21) == Float.floatToRawIntBits(n21)
			&& Float.floatToRawIntBits(p22) == Float.floatToRawIntBits(n22);
	}

	private static boolean transform(float[] m, int d, ModelPart part, boolean parentSame) {
		int p = d - STRIDE;
		float x = part.x / 16, y = part.y / 16, z = part.z / 16;
		float rx = part.xRot, ry = part.yRot, rz = part.zRot;
		if (rx == 0 && ry == 0 && rz == 0) {
			System.arraycopy(m, p, m, d, STRIDE);
		} else {
			rotate(m, p, d, rx, ry, rz, parentSame);
			m[d + 21] = m[p + 21];
		}
		for (int r = 0; r < 3; r++) {
			int i = p + r;
			m[d + 9 + r] = fma(m[i], x, fma(m[i + 3], y, fma(m[i + 6], z, m[i + 9])));
		}
		float sx = part.xScale, sy = part.yScale, sz = part.zScale;
		if (sx == 1 && sy == 1 && sz == 1) return parentSame;
		scale(m, d, sx, sy, sz);
		// Pose.scale post-multiplies the existing inverse transpose. Equal magnitudes
		// only change signs. Anisotropy requires normalization on output, not at each depth.
		if (Math.abs(sx) == Math.abs(sy) && Math.abs(sy) == Math.abs(sz)) {
			if (sx < 0 || sy < 0 || sz < 0) scale(m, d + 12, Math.signum(sx), Math.signum(sy), Math.signum(sz));
		} else {
			scale(m, d + 12, 1 / sx, 1 / sy, 1 / sz);
			m[d + 21] = 0;
		}
		return false;
	}

	private static void scale(float[] m, int d, float x, float y, float z) {
		for (int i = d; i < d + 3; i++) {
			m[i] *= x;
			m[i + 3] *= y;
			m[i + 6] *= z;
		}
	}

	private static void rotate(float[] m, int p, int d, float rx, float ry, float rz, boolean sameNorm) {
		// Match JOML's half-angle rounding, including the nominally unchanged column.
		if (ry == 0 && rz == 0) {
			axis(m, p, d, 0, 3, 6, rx, sameNorm);
		} else if (rx == 0 && rz == 0) {
			axis(m, p, d, 3, 6, 0, ry, sameNorm);
		} else if (rx == 0 && ry == 0) {
			axis(m, p, d, 6, 0, 3, rz, sameNorm);
		} else {
			float w, x, y, z;
			if (rz == 0) {
				float sx = sin(rx * 0.5f), cx = cosFromSin(sx, rx * 0.5f);
				float sy = sin(ry * 0.5f), cy = cosFromSin(sy, ry * 0.5f);
				w = cx * cy;
				x = sx * cy;
				y = cx * sy;
				z = -(sx * sy);
			} else if (ry == 0) {
				float sx = sin(rx * 0.5f), cx = cosFromSin(sx, rx * 0.5f);
				float sz = sin(rz * 0.5f), cz = cosFromSin(sz, rz * 0.5f);
				w = cx * cz;
				x = sx * cz;
				y = sx * sz;
				z = cx * sz;
			} else if (rx == 0) {
				float sy = sin(ry * 0.5f), cy = cosFromSin(sy, ry * 0.5f);
				float sz = sin(rz * 0.5f), cz = cosFromSin(sz, rz * 0.5f);
				w = cy * cz;
				x = -(sy * sz);
				y = sy * cz;
				z = cy * sz;
			} else {
				float sx = sin(rx * 0.5f), cx = cosFromSin(sx, rx * 0.5f);
				float sy = sin(ry * 0.5f), cy = cosFromSin(sy, ry * 0.5f);
				float sz = sin(rz * 0.5f), cz = cosFromSin(sz, rz * 0.5f);
				w = cx * (cy * cz) + sx * (sy * sz);
				x = sx * (cy * cz) - cx * (sy * sz);
				y = cx * (sy * cz) + sx * (cy * sz);
				z = cx * (cy * sz) - sx * (sy * cz);
			}
			float ww = w * w, xx = x * x, yy = y * y, zz = z * z;
			float xy = 2 * (x * y), yz = 2 * (y * z), xz = 2 * (x * z);
			float xw = 2 * (x * w), yw = 2 * (y * w), zw = 2 * (z * w);
			float a = ww + xx - zz - yy, b = xy + zw, c = xz - yw;
			float e = xy - zw, f = yy - zz + ww - xx, g = yz + xw;
			float h = yw + xz, j = yz - xw, k = zz - yy - xx + ww;
			if (sameNorm) {
				for (int i = 0; i < 3; i++) {
					float u = m[p + i], v = m[p + i + 3], r = m[p + i + 6];
					float c0 = u * a + v * b + r * c;
					float c1 = u * e + v * f + r * g;
					float c2 = u * h + v * j + r * k;
					m[d + i] = c0; m[d + 12 + i] = c0;
					m[d + i + 3] = c1; m[d + 15 + i] = c1;
					m[d + i + 6] = c2; m[d + 18 + i] = c2;
				}
			} else {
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
	}

	private static void axis(float[] m, int p, int d, int fixed, int a, int b, float angle, boolean sameNorm) {
		float half = angle * 0.5f;
		float s = sin(half), c = cosFromSin(s, half);
		float sum = c * c + s * s, cos = c * c - s * s, sin = 2 * (s * c);
		if (sameNorm) {
			for (int i = 0; i < 3; i++) {
				float u = m[p + i + a], v = m[p + i + b];
				float cf = m[p + i + fixed] * sum;
				float ca = u * cos + v * sin;
				float cb = v * cos - u * sin;
				m[d + i + fixed] = cf; m[d + 12 + i + fixed] = cf;
				m[d + i + a] = ca; m[d + 12 + i + a] = ca;
				m[d + i + b] = cb; m[d + 12 + i + b] = cb;
			}
		} else {
			for (int base = 0; base <= 12; base += 12) {
				for (int i = base; i < base + 3; i++) {
					float u = m[p + i + a], v = m[p + i + b];
					m[d + i + fixed] = m[p + i + fixed] * sum;
					m[d + i + a] = u * cos + v * sin;
					m[d + i + b] = v * cos - u * sin;
				}
			}
		}
	}

	private static void writeHidden(long address, int slot) {
		long a = address + (long) InstanceRecordLayout.partTexel(slot) * InstanceRecordLayout.TEXEL_BYTES;
		// 64-byte zero via pure JVM intrinsic stores (avoids JNI memSet transition on hidden armor parts).
		MemoryUtil.memPutLong(a, 0L);
		MemoryUtil.memPutLong(a + 8, 0L);
		MemoryUtil.memPutLong(a + 16, 0L);
		MemoryUtil.memPutLong(a + 24, 0L);
		MemoryUtil.memPutLong(a + 32, 0L);
		MemoryUtil.memPutLong(a + 40, 0L);
		MemoryUtil.memPutLong(a + 48, 0L);
		MemoryUtil.memPutLong(a + 56, 0L);
	}
}
