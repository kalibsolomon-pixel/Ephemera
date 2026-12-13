package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.FrameSubmitMatrixPool;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SkyRenderer;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(SkyRenderer.class)
abstract class SkyRendererTransformMixin {
	@Redirect(method = "render",
		at = @At(value = "NEW", target = "()Lcom/mojang/blaze3d/vertex/PoseStack;"), require = 0)
	private PoseStack ephemera$skyStack() {
		return FrameSubmitMatrixPool.freshStack();
	}

	// Keep the sky geometry builder and any persistent matrices outside the frame pool.
	@Redirect(method = {"renderDarkDisc", "renderSun", "renderMoon", "applyCelestialBodyTransform",
		"renderStars", "renderSunriseAndSunset", "renderEndFlash"},
		at = @At(value = "NEW", target = "(Lorg/joml/Matrix4fc;)Lorg/joml/Matrix4f;"), require = 0)
	private Matrix4f ephemera$skyUniform(Matrix4fc source) {
		return FrameSubmitMatrixPool.copyMatrix4f(source);
	}
}
