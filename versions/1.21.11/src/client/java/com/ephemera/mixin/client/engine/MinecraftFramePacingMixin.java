package com.ephemera.mixin.client.engine;

import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.visuals.PerformanceRecorder;
import com.ephemera.visuals.VisualsDiagnostics;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** This version does the whole frame in runTick and reads input right after showing the last one. */
@Mixin(value = Minecraft.class, priority = 10500)
abstract class MinecraftFramePacingMixin {
	@Unique private boolean ephemera$singleTick;

	@Inject(method = "runTick", at = @At("HEAD"))
	private void ephemera$onFrameHead(boolean advanceGameTime, CallbackInfo ci) {
		ephemera$singleTick = false;
		EphemeraPacerRuntime.onFrameHead((Minecraft) (Object) this);
	}

	@ModifyExpressionValue(method = "runTick", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/DeltaTracker$Timer;advanceTime(JZ)I"))
	private int ephemera$countTicks(int ticks) {
		ephemera$singleTick = ticks == 1;
		return ticks;
	}

	@Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;tick()V"))
	private void ephemera$beforeSingleTick(boolean advanceGameTime, CallbackInfo ci) {
		if (ephemera$singleTick) {
			ephemera$singleTick = false;
			EphemeraPacerRuntime.beforeSingleTick((Minecraft) (Object) this);
		}
	}

	@Inject(method = "tick", at = @At("HEAD"))
	private void ephemera$onGameTick(CallbackInfo ci) {
		EphemeraPacerRuntime.onGameTickRan();
	}

	@Inject(method = "runTick", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/MouseHandler;handleAccumulatedMovement()V"))
	private void ephemera$beforeMouseMovement(boolean advanceGameTime, CallbackInfo ci) {
		Minecraft mc = (Minecraft) (Object) this;
		EphemeraPacerRuntime.beforeMouseMovement(mc);
		VisualsDiagnostics.onMouseSample(mc);
	}

	@Inject(method = "runTick", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/systems/RenderSystem;limitDisplayFPS(I)V"))
	private void ephemera$limit(boolean advanceGameTime, CallbackInfo ci) {
		PerformanceRecorder.enter("frameLimiter");
	}

	@Inject(method = "runTick", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/systems/RenderSystem;limitDisplayFPS(I)V", shift = At.Shift.AFTER))
	private void ephemera$limited(boolean advanceGameTime, CallbackInfo ci) {
		PerformanceRecorder.exit();
	}

	@Inject(method = "runTick", at = @At(value = "INVOKE", target = "Ljava/lang/Thread;yield()V"))
	private void ephemera$onRenderFrameEnd(boolean advanceGameTime, CallbackInfo ci) {
		EphemeraPacerRuntime.onRenderFrameEnd();
	}
}
