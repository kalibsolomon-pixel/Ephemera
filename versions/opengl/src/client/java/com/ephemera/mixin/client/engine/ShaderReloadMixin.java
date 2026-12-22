package com.ephemera.mixin.client.engine;

import com.ephemera.render.instancing.InstancedModels;
import com.ephemera.render.terrain.ArenaTerrain;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.profiling.ProfilerFiller;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ShaderManager.class)
abstract class ShaderReloadMixin {
	@Inject(method = "apply(Lnet/minecraft/client/renderer/ShaderManager$Configs;Lnet/minecraft/server/packs/resources/ResourceManager;Lnet/minecraft/util/profiling/ProfilerFiller;)V",
		at = @At("RETURN"))
	private void ephemera$reload(ShaderManager.Configs configs, ResourceManager resources, ProfilerFiller profiler, CallbackInfo ci) {
		InstancedModels.onResourceReload();
		ArenaTerrain.onResourceReload();
	}
}
