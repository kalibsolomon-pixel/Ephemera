package com.ephemera.mixin.client.engine;

import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.FrameStallDiagnostics;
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
	@Unique private long ephemera$tickStartNs;

	@Inject(method = "runTick", at = @At("HEAD"))
	private void ephemera$onFrameHead(boolean advanceGameTime, CallbackInfo ci) {
		ephemera$singleTick = false;
		Minecraft mc = (Minecraft) (Object) this;
		// 1.21.11 polls inside flipFrame (before onRenderFrameEnd) via RenderSystemPollEventsMixin;
		// initialize frame diagnostics, polling monitor, and Win32 poll-gate state cleanly once at
		// runTick HEAD before onFrameHead runs.
		FrameStallDiagnostics.markPollCyclesOwnedByMixin();
		EphemeraPacerRuntime.onBeforeInputPoll(mc);
		EphemeraPacerRuntime.onFrameHead(mc);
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
		if (FrameStallDiagnostics.isEnabled()) {
			ephemera$tickStartNs = System.nanoTime();
			FrameStallDiagnostics.beginTick();
		} else {
			ephemera$tickStartNs = 0L;
		}
		EphemeraPacerRuntime.onGameTickRan();
	}

	@Inject(method = "tick", at = @At("RETURN"))
	private void ephemera$onGameTickEnd(CallbackInfo ci) {
		long start = ephemera$tickStartNs;
		ephemera$tickStartNs = 0L;
		if (start != 0L) {
			FrameStallDiagnostics.endTick(System.nanoTime() - start);
		}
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
