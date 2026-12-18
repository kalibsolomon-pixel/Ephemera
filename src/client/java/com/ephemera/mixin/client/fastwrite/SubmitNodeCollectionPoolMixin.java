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
 * Routes per-submit {@link PoseStack.Pose#copy()} and {@code new Matrix4f(Matrix4fc)} across
 * {@link SubmitNodeCollection} through {@link FrameSubmitMatrixPool}, eliminating per-frame
 * render-thread matrix churn in entity, item, and block-entity scenes on both MC 26.2 and MC 26.3.
 */
@Mixin(SubmitNodeCollection.class)
abstract class SubmitNodeCollectionPoolMixin {
	@Redirect(
		method = {"submitModel", "submitItem", "submitFlame", "submitBlockModel", "submitCustomGeometry"},
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/PoseStack$Pose;copy()Lcom/mojang/blaze3d/vertex/PoseStack$Pose;"),
		require = 5
	)
	private PoseStack.Pose ephemera$poolPoseCopy(PoseStack.Pose pose) {
		return FrameSubmitMatrixPool.copyPose(pose);
	}

	@Redirect(
		// 26.3 moves the text matrix copy from submitText into submitTextPart.
		method = {"submitShadow", "submitNameTag", "submitLeash", "submitMovingBlock", "submitText", "submitTextPart"},
		at = @At(value = "NEW", target = "(Lorg/joml/Matrix4fc;)Lorg/joml/Matrix4f;"),
		require = 6
	)
	private Matrix4f ephemera$poolMatrixCopy(Matrix4fc matrix) {
		return FrameSubmitMatrixPool.copyMatrix4f(matrix);
	}
}
