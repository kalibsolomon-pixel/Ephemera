package com.ephemera.render.instancing;

import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import net.minecraft.client.model.geom.ModelPart;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;

/**
 * Cycle-local, zero-allocation exact-value limb pose cache shared across a humanoid entity's body
 * and armor pieces ({@code head, hat, body, right_arm, left_arm, right_leg, left_leg}).
 *
 * <p>Never assumes poses match: every reused 64-byte part transform record requires exact raw-bit
 * equality of the submit's 3x4 affine matrix, 3x3 normal matrix, trusted-normal flag, {@code root}
 * part transform (9 floats), and the limb's own 9 floats (plus {@code head} for {@code hat}).
 * Visibility and {@code skipDraw} are always evaluated from the destination armor part, and headers
 * (color/light/overlay/UV) are always written fresh per layer.
 */
final class HumanoidPoseShare {
	static final int MAX_PARTS = 8; // 1..7 semantic parts; index 0 unused

	static final class Entry {
		// 12 affine + 9 normal + 1 trusted = 22 ints
		final int[] poseBits = new int[22];
		final int[] rootBits = new int[9];
		int presentMask;
		final int[] partBits = new int[MAX_PARTS * 9];
		final InstanceStaging[] partData = new InstanceStaging[MAX_PARTS];
		final long[] partOffset = new long[MAX_PARTS];

		void clear() {
			presentMask = 0;
			Arrays.fill(partData, null);
		}

		void captureSubmitPose(PoseStack.Pose submit, boolean trusted) {
			Matrix4f p = submit.pose();
			Matrix3f n = submit.normal();
			int[] b = poseBits;
			b[0] = Float.floatToRawIntBits(p.m00()); b[1] = Float.floatToRawIntBits(p.m01()); b[2] = Float.floatToRawIntBits(p.m02());
			b[3] = Float.floatToRawIntBits(p.m10()); b[4] = Float.floatToRawIntBits(p.m11()); b[5] = Float.floatToRawIntBits(p.m12());
			b[6] = Float.floatToRawIntBits(p.m20()); b[7] = Float.floatToRawIntBits(p.m21()); b[8] = Float.floatToRawIntBits(p.m22());
			b[9] = Float.floatToRawIntBits(p.m30()); b[10] = Float.floatToRawIntBits(p.m31()); b[11] = Float.floatToRawIntBits(p.m32());
			b[12] = Float.floatToRawIntBits(n.m00()); b[13] = Float.floatToRawIntBits(n.m01()); b[14] = Float.floatToRawIntBits(n.m02());
			b[15] = Float.floatToRawIntBits(n.m10()); b[16] = Float.floatToRawIntBits(n.m11()); b[17] = Float.floatToRawIntBits(n.m12());
			b[18] = Float.floatToRawIntBits(n.m20()); b[19] = Float.floatToRawIntBits(n.m21()); b[20] = Float.floatToRawIntBits(n.m22());
			b[21] = trusted ? 1 : 0;
		}

		boolean matchesSubmitPose(PoseStack.Pose submit, boolean trusted) {
			int[] b = poseBits;
			if (b[21] != (trusted ? 1 : 0)) {
				return false;
			}
			Matrix4f p = submit.pose();
			if (b[9] != Float.floatToRawIntBits(p.m30())
					|| b[10] != Float.floatToRawIntBits(p.m31())
					|| b[11] != Float.floatToRawIntBits(p.m32())
					|| b[0] != Float.floatToRawIntBits(p.m00())
					|| b[1] != Float.floatToRawIntBits(p.m01())
					|| b[2] != Float.floatToRawIntBits(p.m02())
					|| b[3] != Float.floatToRawIntBits(p.m10())
					|| b[4] != Float.floatToRawIntBits(p.m11())
					|| b[5] != Float.floatToRawIntBits(p.m12())
					|| b[6] != Float.floatToRawIntBits(p.m20())
					|| b[7] != Float.floatToRawIntBits(p.m21())
					|| b[8] != Float.floatToRawIntBits(p.m22())) {
				return false;
			}
			Matrix3f n = submit.normal();
			return b[12] == Float.floatToRawIntBits(n.m00())
				&& b[13] == Float.floatToRawIntBits(n.m01())
				&& b[14] == Float.floatToRawIntBits(n.m02())
				&& b[15] == Float.floatToRawIntBits(n.m10())
				&& b[16] == Float.floatToRawIntBits(n.m11())
				&& b[17] == Float.floatToRawIntBits(n.m12())
				&& b[18] == Float.floatToRawIntBits(n.m20())
				&& b[19] == Float.floatToRawIntBits(n.m21())
				&& b[20] == Float.floatToRawIntBits(n.m22());
		}

		void captureRoot(ModelPart root) {
			writePartBits(rootBits, 0, root);
		}

		boolean matchesRoot(ModelPart root) {
			return samePartBits(rootBits, 0, root);
		}

		void recordPart(int sem, ModelPart part, InstanceStaging data, long byteOffset) {
			writePartBits(partBits, sem * 9, part);
			partData[sem] = data;
			partOffset[sem] = byteOffset;
			presentMask |= 1 << sem;
		}

		boolean matchesPart(int sem, ModelPart part) {
			return (presentMask & (1 << sem)) != 0 && samePartBits(partBits, sem * 9, part);
		}

		long donorAddress(int sem) {
			return partData[sem].address() + partOffset[sem];
		}

		private static void writePartBits(int[] dst, int off, ModelPart part) {
			dst[off] = Float.floatToRawIntBits(part.x);
			dst[off + 1] = Float.floatToRawIntBits(part.y);
			dst[off + 2] = Float.floatToRawIntBits(part.z);
			dst[off + 3] = Float.floatToRawIntBits(part.xRot);
			dst[off + 4] = Float.floatToRawIntBits(part.yRot);
			dst[off + 5] = Float.floatToRawIntBits(part.zRot);
			dst[off + 6] = Float.floatToRawIntBits(part.xScale);
			dst[off + 7] = Float.floatToRawIntBits(part.yScale);
			dst[off + 8] = Float.floatToRawIntBits(part.zScale);
		}

		private static boolean samePartBits(int[] src, int off, ModelPart part) {
			return src[off] == Float.floatToRawIntBits(part.x)
				&& src[off + 1] == Float.floatToRawIntBits(part.y)
				&& src[off + 2] == Float.floatToRawIntBits(part.z)
				&& src[off + 3] == Float.floatToRawIntBits(part.xRot)
				&& src[off + 4] == Float.floatToRawIntBits(part.yRot)
				&& src[off + 5] == Float.floatToRawIntBits(part.zRot)
				&& src[off + 6] == Float.floatToRawIntBits(part.xScale)
				&& src[off + 7] == Float.floatToRawIntBits(part.yScale)
				&& src[off + 8] == Float.floatToRawIntBits(part.zScale);
		}
	}

	private static final int MAX_ENTRIES = 512;
	private final Reference2IntOpenHashMap<Object> byState = new Reference2IntOpenHashMap<>(64);
	private final ArrayList<Entry> pool = new ArrayList<>(64);
	private int used;

	HumanoidPoseShare() {
		byState.defaultReturnValue(-1);
	}

	@Nullable Entry lookupOrAllocate(Object state, PoseStack.Pose submitPose, boolean trusted) {
		int idx = byState.getInt(state);
		if (idx >= 0) {
			Entry e = pool.get(idx);
			return e.matchesSubmitPose(submitPose, trusted) ? e : null;
		}
		if (used >= MAX_ENTRIES) {
			return null;
		}
		Entry e;
		if (used < pool.size()) {
			e = pool.get(used);
			e.clear();
		} else {
			e = new Entry();
			pool.add(e);
		}
		e.captureSubmitPose(submitPose, trusted);
		byState.put(state, used++);
		return e;
	}

	void clear() {
		byState.clear();
		for (int i = 0; i < used; i++) {
			pool.get(i).clear();
		}
		used = 0;
	}
}
