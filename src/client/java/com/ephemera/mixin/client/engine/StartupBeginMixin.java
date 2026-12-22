package com.ephemera.mixin.client.engine;

import com.ephemera.startup.StartupWarmup;
import net.minecraft.SharedConstants;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The game's first call. Every mod has registered its class changes by then, and the data fixers need the version. */
@Mixin(SharedConstants.class)
abstract class StartupBeginMixin {
	@Inject(method = "tryDetectVersion", at = @At("RETURN"))
	private static void ephemera$begin(CallbackInfo ci) {
		StartupWarmup.begin();
	}
}
