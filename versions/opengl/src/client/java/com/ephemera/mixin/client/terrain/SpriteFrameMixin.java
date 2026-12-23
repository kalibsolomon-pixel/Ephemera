package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.VisibleSpriteTracker;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class SpriteFrameMixin {
	@Inject(method = "runTick", at = @At("HEAD"))
	private void ephemera$beginFrame(CallbackInfo ci) {
		VisibleSpriteTracker.beginFrame();
	}
}
