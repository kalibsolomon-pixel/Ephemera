package com.ephemera.mixin.client.particle;

import com.ephemera.render.culling.ParticleCullingManager;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.particle.QuadParticleGroup;
import net.minecraft.client.particle.SingleQuadParticle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(QuadParticleGroup.class)
abstract class QuadParticleCullingMixin {
	@ModifyExpressionValue(method = "extractRenderState", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/culling/Frustum;pointInFrustum(DDD)Z"))
	private boolean ephemera$visible(boolean onScreen, @Local SingleQuadParticle particle, @Local(argsOnly = true) float partialTick) {
		if (!onScreen) return false;
		ParticlePositionAccessor at = (ParticlePositionAccessor) particle;
		return !ParticleCullingManager.hides(particle, ((ParticleLayerInvoker) particle).ephemera$layer(),
			at.ephemera$x(), at.ephemera$y(), at.ephemera$z(), partialTick);
	}
}
