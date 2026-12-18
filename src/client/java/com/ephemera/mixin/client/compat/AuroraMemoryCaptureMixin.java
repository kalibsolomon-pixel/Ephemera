package com.ephemera.mixin.client.compat;

import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.llamalad7.mixinextras.expression.Definition;
import com.llamalad7.mixinextras.expression.Expression;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Observe Aurora Memory's own periodic keyframe check, only reached while recording. */
@Pseudo
@Mixin(targets = "com.aurora.client.memory.MemoryCapture", remap = false)
abstract class AuroraMemoryCaptureMixin {
	@Definition(id = "now", method = "Lcom/aurora/client/memory/MemoryRecorder;now()J")
	@Definition(id = "lastKeyframeMs", field = "Lcom/aurora/client/memory/MemoryCapture;lastKeyframeMs:J")
	@Expression("now() - lastKeyframeMs")
	@ModifyExpressionValue(method = "tick(Lnet/minecraft/client/Minecraft;)V",
		at = @At("MIXINEXTRAS:EXPRESSION"), require = 0)
	private static long ephemera$forecastKeyframe(long elapsedMs) {
		// Aurora 3.13 takes a snapshot every 30 seconds. Leave its clock and decision intact.
		if (elapsedMs >= 29_925L) {
			EphemeraPacerRuntime.expectReplayTick(30_000L - elapsedMs);
		}
		return elapsedMs;
	}
}
