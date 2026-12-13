package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.FrameSubmitMatrixPool;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * These 26.2 copies feed dynamic uniforms whose lifetime ends with the frame. A layer can modify its
 * matrix before upload, and the uniform cache may still compare it with the next draw. Give each
 * call its own slot and leave the public RenderSystem copy method unchanged for other callers.
 */
@Mixin({RenderType.class, QuadParticleFeatureRenderer.class, SkyRenderer.class, CloudRenderer.class})
abstract class ModelViewUniformMixin {
	@Redirect(method = {"prepare", "finishPrepare", "renderSkyDisc", "renderEndSky", "render"},
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;getModelViewMatrixCopy()Lorg/joml/Matrix4f;"),
		require = 1)
	private Matrix4f ephemera$copyModelViewForUniform() {
		return FrameSubmitMatrixPool.copyMatrix4f(RenderSystem.getModelViewStack());
	}
}
