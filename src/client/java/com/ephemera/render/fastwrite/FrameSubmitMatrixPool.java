package com.ephemera.render.fastwrite;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Render-thread-only, top-level-frame-scoped arena pool for short-lived {@link PoseStack.Pose}
 * and {@link Matrix4f} copies used by submit nodes and per-frame transform uniforms.
 *
 * <p>Because Minecraft owns multiple {@code SubmitNodeStorage} instances per frame
 * ({@code LevelRenderer}, {@code GameRenderer}, {@code GuiItemAtlas}, and each
 * {@code PictureInPictureRenderer}), the arena is NEVER reset inside {@code PreparedFrame.close()};
 * it resets strictly once per top-level frame at {@code Minecraft.renderFrame} RETURN (and
 * defensively at {@code runTick} HEAD), when every storage for that frame has completed rendering.
 */
public final class FrameSubmitMatrixPool {
	// Dense crowds (dense_world_crowd) overflow the previous 4096/2048 caps and fall back to heap
	// allocation, which JFR showed as Matrix4f being the #2 Render-thread allocation class at
	// 248 MB. The caps bound the pooled footprint at ~16384 * Pose + 8192 * Matrix4f (~4 MB heap);
	// idleFrames tracks quiet frames so a one-off spike does not retain it forever.
	private static final int MAX_POSES = 16384;
	private static final int MAX_MATRICES = 8192;
	private static final int TRIM_POSES = 256;
	private static final int TRIM_MATRICES = 128;
	private static final int IDLE_FRAMES_BEFORE_TRIM = 600;
	private static final long MIN_QUIET_NS = 10_000_000_000L;
	private static long quietSinceNs;

	private static PoseStack.Pose[] poses = new PoseStack.Pose[128];
	private static int poseUsed;
	private static int poseAllocated;

	private static Matrix4f[] matrices = new Matrix4f[128];
	private static int matrixUsed;
	private static int matrixAllocated;

	private static final PoseStack[] stacks = new PoseStack[8];
	private static int stackUsed;

	private static int idleFrames;

	private static volatile Thread renderThread;

	private FrameSubmitMatrixPool() {}

	private static boolean onRenderThread() {
		Thread cur = Thread.currentThread();
		if (cur == renderThread) {
			return true;
		}
		if (renderThread == null && RenderSystem.isOnRenderThread()) {
			renderThread = cur;
			return true;
		}
		return false;
	}

	/** One stack per world, feature, sky or hand pass, including nested views within the frame. */
	public static PoseStack freshStack() {
		if (!onRenderThread() || stackUsed == stacks.length) {
			return new PoseStack();
		}
		int index = stackUsed++;
		PoseStack stack = stacks[index];
		if (stack == null || !stack.isEmpty()) {
			return stacks[index] = new PoseStack();
		}
		// setIdentity resets the root pose, normal matrix and trusted-normal flag.
		// pushPose overwrites each deeper slot from its parent before exposing it.
		stack.setIdentity();
		return stack;
	}

	public static PoseStack.Pose copyPose(PoseStack.Pose src) {
		if (!onRenderThread()) {
			return src.copy();
		}
		int idx = poseUsed;
		if (idx >= MAX_POSES) {
			return src.copy();
		}
		PoseStack.Pose[] arr = poses;
		if (idx >= arr.length) {
			int next = Math.min(MAX_POSES, arr.length << 1);
			arr = java.util.Arrays.copyOf(arr, next);
			poses = arr;
		}
		PoseStack.Pose dst;
		if (idx < poseAllocated) {
			dst = arr[idx];
			dst.set(src);
		} else {
			dst = src.copy();
			arr[idx] = dst;
			poseAllocated = idx + 1;
		}
		poseUsed = idx + 1;
		return dst;
	}

	public static Matrix4f copyMatrix4f(Matrix4fc src) {
		if (!onRenderThread()) {
			return new Matrix4f(src);
		}
		int idx = matrixUsed;
		if (idx >= MAX_MATRICES) {
			return new Matrix4f(src);
		}
		Matrix4f[] arr = matrices;
		if (idx >= arr.length) {
			int next = Math.min(MAX_MATRICES, arr.length << 1);
			arr = java.util.Arrays.copyOf(arr, next);
			matrices = arr;
		}
		Matrix4f dst;
		if (idx < matrixAllocated) {
			dst = arr[idx];
			dst.set(src);
		} else {
			dst = new Matrix4f(src);
			arr[idx] = dst;
			matrixAllocated = idx + 1;
		}
		matrixUsed = idx + 1;
		return dst;
	}

	/**
	 * Rewinds the frame arena once all top-level storages for the frame have finished rendering.
	 * After a sustained quiet stretch the backing arrays shrink back to the trim baseline so a
	 * one-off dense-crowd spike does not retain its peak footprint forever. The arena
	 * rewinds at both frame boundaries, so counting rewinds alone trims it far too
	 * often in uncapped play. Keep initialized slots in the retained prefix.
	 */
	public static void resetFrame() {
		boolean oversized = poses.length > TRIM_POSES || matrices.length > TRIM_MATRICES;
		resetFrame(oversized && (idleFrames == 0 || idleFrames >= IDLE_FRAMES_BEFORE_TRIM - 1)
			? System.nanoTime() : 0L);
	}

	static void resetFrame(long nowNs) {
		if (poseUsed > TRIM_POSES || matrixUsed > TRIM_MATRICES
				|| (poses.length <= TRIM_POSES && matrices.length <= TRIM_MATRICES)) {
			idleFrames = 0;
			quietSinceNs = 0L;
		} else {
			if (idleFrames == 0) quietSinceNs = nowNs;
			if (++idleFrames >= IDLE_FRAMES_BEFORE_TRIM) {
				if (nowNs - quietSinceNs >= MIN_QUIET_NS) {
					if (poses.length > TRIM_POSES) {
						poses = java.util.Arrays.copyOf(poses, TRIM_POSES);
						poseAllocated = Math.min(poseAllocated, TRIM_POSES);
					}
					if (matrices.length > TRIM_MATRICES) {
						matrices = java.util.Arrays.copyOf(matrices, TRIM_MATRICES);
						matrixAllocated = Math.min(matrixAllocated, TRIM_MATRICES);
					}
					idleFrames = 0;
					quietSinceNs = 0L;
				} else {
					// Recheck at the next quiet interval to keep clock reads infrequent.
					idleFrames = 1;
				}
			}
		}
		poseUsed = 0;
		matrixUsed = 0;
		stackUsed = 0;
	}

	/** Releases retained backing arrays on world/dispatcher teardown. */
	public static void release() {
		stackUsed = 0;
		java.util.Arrays.fill(stacks, null);
		poseUsed = 0;
		poseAllocated = 0;
		matrixUsed = 0;
		matrixAllocated = 0;
		idleFrames = 0;
		quietSinceNs = 0L;
		if (poses.length > 256) {
			poses = new PoseStack.Pose[128];
		} else {
			java.util.Arrays.fill(poses, null);
		}
		if (matrices.length > 256) {
			matrices = new Matrix4f[128];
		} else {
			java.util.Arrays.fill(matrices, null);
		}
	}
}
