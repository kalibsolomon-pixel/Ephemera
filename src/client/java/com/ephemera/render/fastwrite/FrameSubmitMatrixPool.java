package com.ephemera.render.fastwrite;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Render-thread-only, top-level-frame-scoped arena pool for short-lived {@link PoseStack.Pose}
 * and {@link Matrix4f} copies created by {@code SubmitNodeCollection.submitModel} and
 * {@code submitShadow}.
 *
 * <p>Because Minecraft owns multiple {@code SubmitNodeStorage} instances per frame
 * ({@code LevelRenderer}, {@code GameRenderer}, {@code GuiItemAtlas}, and each
 * {@code PictureInPictureRenderer}), the arena is NEVER reset inside {@code PreparedFrame.close()};
 * it resets strictly once per top-level frame at {@code Minecraft.renderFrame} RETURN (and
 * defensively at {@code runTick} HEAD), when every storage for that frame has completed rendering.
 */
public final class FrameSubmitMatrixPool {
	private static final int MAX_POSES = 4096;
	private static final int MAX_MATRICES = 2048;

	private static PoseStack.Pose[] poses = new PoseStack.Pose[128];
	private static int poseUsed;
	private static int poseAllocated;

	private static Matrix4f[] matrices = new Matrix4f[128];
	private static int matrixUsed;
	private static int matrixAllocated;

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

	/** Rewinds the frame arena once all top-level storages for the frame have finished rendering. */
	public static void resetFrame() {
		poseUsed = 0;
		matrixUsed = 0;
	}

	/** Releases retained backing arrays on world/dispatcher teardown. */
	public static void release() {
		poseUsed = 0;
		poseAllocated = 0;
		matrixUsed = 0;
		matrixAllocated = 0;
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
