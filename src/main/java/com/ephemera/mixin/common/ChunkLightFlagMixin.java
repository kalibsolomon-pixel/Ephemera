package com.ephemera.mixin.common;

import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Setting the flag to the value it has is no change to save. */
@Mixin(ChunkAccess.class)
abstract class ChunkLightFlagMixin {
	@Shadow private volatile boolean isLightCorrect;

	@Inject(method = "setLightCorrect", at = @At("HEAD"), cancellable = true)
	private void ephemera$sameValue(boolean correct, CallbackInfo ci) {
		if (isLightCorrect == correct) ci.cancel();
	}
}
