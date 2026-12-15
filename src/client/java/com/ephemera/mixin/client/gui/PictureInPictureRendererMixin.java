package com.ephemera.mixin.client.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Reuses a per-renderer {@link PoseStack} across {@link PictureInPictureRenderer#prepare} calls
 * on the render thread, eliminating per-frame {@code PoseStack} / {@code ArrayList} / matrix
 * allocations whenever a 3D entity doll (Survival/Creative/Horse inventory, paperdoll HUD) or
 * other picture-in-picture element re-renders at high refresh rates.
 */
@Mixin(PictureInPictureRenderer.class)
abstract class PictureInPictureRendererMixin {
	@Unique private PoseStack ephemera$poseStack;

	@Redirect(
		method = "prepare",
		at = @At(value = "NEW", target = "()Lcom/mojang/blaze3d/vertex/PoseStack;"),
		require = 0
	)
	private PoseStack ephemera$reusePoseStack() {
		if (!RenderSystem.isOnRenderThread()) {
			return new PoseStack();
		}
		PoseStack stack = this.ephemera$poseStack;
		if (stack == null) {
			stack = new PoseStack();
			this.ephemera$poseStack = stack;
		} else {
			while (!stack.isEmpty()) {
				stack.popPose();
			}
			stack.setIdentity();
		}
		return stack;
	}
}
