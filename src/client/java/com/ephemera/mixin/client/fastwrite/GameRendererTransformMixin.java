package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.FrameSubmitMatrixPool;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Camera bobbing and first-person item transforms are only used during this frame. */
@Mixin(GameRenderer.class)
abstract class GameRendererTransformMixin {
	@Redirect(method = {"renderLevel", "renderItemInHand"},
		at = @At(value = "NEW", target = "()Lcom/mojang/blaze3d/vertex/PoseStack;"), require = 0)
	private PoseStack ephemera$cameraStack() {
		return FrameSubmitMatrixPool.freshStack();
	}

	@Redirect(method = "renderLevel",
		at = @At(value = "NEW", target = "(Lorg/joml/Matrix4fc;)Lorg/joml/Matrix4f;"), require = 0)
	private Matrix4f ephemera$projectionCopy(Matrix4fc projection) {
		return FrameSubmitMatrixPool.copyMatrix4f(projection);
	}
}
