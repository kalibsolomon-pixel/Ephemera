package com.ephemera.mixin.client.engine;

import com.ephemera.visuals.PerformanceRecorder;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.client.Minecraft;
import net.minecraft.util.profiling.ProfilerFiller;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The game asks for its profiler once at the start of every frame. */
@Mixin(Minecraft.class)
abstract class PerformanceRecorderMixin {
	@ModifyReturnValue(method = "constructProfiler", at = @At("RETURN"))
	private ProfilerFiller ephemera$record(ProfilerFiller profiler) {
		return PerformanceRecorder.decorate(profiler);
	}

	@Inject(method = "destroy", at = @At("HEAD"))
	private void ephemera$saveRecording(CallbackInfo ci) {
		PerformanceRecorder.stop(true);
	}
}
