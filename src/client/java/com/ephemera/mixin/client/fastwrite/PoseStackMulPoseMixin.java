package com.ephemera.mixin.client.fastwrite;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import org.joml.Matrix3f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates the transient {@code new Matrix3f(matrix)} allocation inside
 * {@code PoseStack.Pose.mulPose(Matrix4fc)} on the render thread by reusing a single scratch
 * {@link Matrix3f} populated via {@link Matrix3f#set(Matrix4fc)} (bit-exact with JOML's
 * constructor and {@code Matrix3f.mul} FMA ordering). Off-thread callers allocate normally.
 */
@Mixin(PoseStack.Pose.class)
abstract class PoseStackMulPoseMixin {
	@Unique private static final Matrix3f EPHEMERA$RENDER_SCRATCH = new Matrix3f();
	@Unique private static volatile Thread ephemera$renderThread;

	@Unique
	private static boolean ephemera$isRenderThread() {
		Thread cur = Thread.currentThread();
		if (cur == ephemera$renderThread) {
			return true;
		}
		if (ephemera$renderThread == null && RenderSystem.isOnRenderThread()) {
			ephemera$renderThread = cur;
			return true;
		}
		return false;
	}

	@Redirect(
		method = "mulPose(Lorg/joml/Matrix4fc;)V",
		at = @At(value = "NEW", target = "(Lorg/joml/Matrix4fc;)Lorg/joml/Matrix3f;")
	)
	private Matrix3f ephemera$reuseNormalScratch(Matrix4fc matrix) {
		if (ephemera$isRenderThread()) {
			return EPHEMERA$RENDER_SCRATCH.set(matrix);
		}
		return new Matrix3f(matrix);
	}
}
