package com.ephemera.mixin.client.particle;

import com.ephemera.render.culling.ParticleCullingManager;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.ParticleEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ParticleEngine.class)
abstract class ParticleEngineCullingMixin {
	@Shadow protected ClientLevel level;

	@Inject(method = "extract", at = @At("HEAD"))
	private void ephemera$begin(CallbackInfo ci, @Local(argsOnly = true) Camera camera) {
		ParticleCullingManager.beginFrame(camera, this.level == null ? 0 : this.level.getGameTime());
	}

	@Inject(method = {"extract", "setLevel", "clearParticles"}, at = @At("RETURN"))
	private void ephemera$end(CallbackInfo ci) {
		ParticleCullingManager.endFrame();
	}
}
