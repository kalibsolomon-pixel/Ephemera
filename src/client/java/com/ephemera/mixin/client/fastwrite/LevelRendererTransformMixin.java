package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.FrameSubmitMatrixPool;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(LevelRenderer.class)
abstract class LevelRendererTransformMixin {
	// 26.3 moved sky rendering to SkyRenderer and removed the separate always-on-top pass.
	@Redirect(method = {"submitFeatures", "lambda$addSkyPass$0", "lambda$addAlwaysOnTopPass$0"},
		at = @At(value = "NEW", target = "()Lcom/mojang/blaze3d/vertex/PoseStack;"), require = 0)
	private PoseStack ephemera$featureStack() {
		return FrameSubmitMatrixPool.freshStack();
	}
}
