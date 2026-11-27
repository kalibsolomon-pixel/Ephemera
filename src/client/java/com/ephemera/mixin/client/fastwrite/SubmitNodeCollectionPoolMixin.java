package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.FrameSubmitMatrixPool;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SubmitNodeCollection;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Routes per-submit {@link PoseStack.Pose#copy()} in {@link SubmitNodeCollection#submitModel}
 * and {@code new Matrix4f(Matrix4fc)} in {@link SubmitNodeCollection#submitShadow} through
 * {@link FrameSubmitMatrixPool}, eliminating ~170 MB / 6s of render-thread matrix churn in
 * entity/block-entity-heavy scenes on both MC 26.2 and MC 26.3.
 */
@Mixin(SubmitNodeCollection.class)
abstract class SubmitNodeCollectionPoolMixin {
	@Redirect(
		method = "submitModel",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack$Pose;copy()Lcom/mojang/blaze3d/vertex/PoseStack$Pose;")
	)
	private PoseStack.Pose ephemera$poolModelPoseCopy(PoseStack.Pose pose) {
		return FrameSubmitMatrixPool.copyPose(pose);
	}

	@Redirect(
		method = "submitShadow",
		at = @At(value = "NEW", target = "(Lorg/joml/Matrix4fc;)Lorg/joml/Matrix4f;")
	)
	private Matrix4f ephemera$poolShadowMatrixCopy(Matrix4fc matrix) {
		return FrameSubmitMatrixPool.copyMatrix4f(matrix);
	}
}
