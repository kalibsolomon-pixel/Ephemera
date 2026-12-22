package com.ephemera.mixin.client.engine;

import com.ephemera.render.instancing.StillModels;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class MinecraftStillTickMixin {
	@Inject(method = "tick", at = @At("HEAD"))
	private void ephemera$stillTick(CallbackInfo ci) {
		StillModels.tick();
	}
}
