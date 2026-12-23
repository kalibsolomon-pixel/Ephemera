package com.ephemera.mixin.client.engine;

import com.ephemera.visuals.PerformanceRecorder;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Later versions mark these two waits themselves. */
@Mixin(RenderSystem.class)
abstract class RecorderSwapMixin {
	@Inject(method = "flipFrame", at = @At("HEAD"))
	private static void ephemera$swap(CallbackInfo ci) {
		PerformanceRecorder.enter("swapBuffers");
	}

	@Inject(method = "flipFrame", at = @At("RETURN"))
	private static void ephemera$swapped(CallbackInfo ci) {
		PerformanceRecorder.exit();
	}

	@Inject(method = "limitDisplayFPS", at = @At("HEAD"))
	private static void ephemera$limit(CallbackInfo ci) {
		PerformanceRecorder.enter("frameLimiter");
	}

	@Inject(method = "limitDisplayFPS", at = @At("RETURN"))
	private static void ephemera$limited(CallbackInfo ci) {
		PerformanceRecorder.exit();
	}
}
