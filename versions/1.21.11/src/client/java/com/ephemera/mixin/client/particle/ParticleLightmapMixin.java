package com.ephemera.mixin.client.particle;

import com.ephemera.render.culling.ParticleCullingManager;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndTintGetter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(Particle.class)
abstract class ParticleLightmapMixin {
	@Redirect(method = "getLightColor", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/LevelRenderer;getLightColor(Lnet/minecraft/world/level/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;)I"))
	private int ephemera$light(BlockAndTintGetter level, BlockPos pos) {
		int light = ParticleCullingManager.light(pos);
		if (light == -1) {
			light = LevelRenderer.getLightColor(level, pos);
			ParticleCullingManager.light(pos, light);
		}
		return light;
	}
}
