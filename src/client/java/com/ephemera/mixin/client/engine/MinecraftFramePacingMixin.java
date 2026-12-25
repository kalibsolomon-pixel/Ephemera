package com.ephemera.mixin.client.engine;

import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.ephemera.visuals.VisualsDiagnostics;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Coordinates Ephemera's two-stage frame pacer (Stage 1 at {@code runTick} HEAD, 20 Hz game-tick
 * tracking at {@code tick} HEAD, and fallback/end-of-frame tracking at {@code renderFrame} TAIL).
 * Paired Aurora clients provide their FPS cap before frame hooks read it.
 */
@Mixin(value = Minecraft.class, priority = 10500)
abstract class MinecraftFramePacingMixin {
	@Unique private MouseHandler ephemera$pendingMouse;
	@Unique private boolean ephemera$singleTick;
	@Unique private long ephemera$tickStartNs;

	@Inject(
		method = "run",
		at = @At(value = "INVOKE", target = "Lcom/mojang/jtracy/DiscontinuousFrame;start()V", shift = At.Shift.AFTER)
	)
	private void ephemera$onBeforeRunPollEvents(CallbackInfo ci) {
		EphemeraPacerRuntime.onBeforeInputPoll((Minecraft) (Object) this);
	}

	@Inject(method = "runTick", at = @At("HEAD"))
	private void ephemera$onFrameHead(boolean advanceGameTime, CallbackInfo ci) {
		ephemera$singleTick = false;
		EphemeraPacerRuntime.onFrameHead((Minecraft) (Object) this);
	}

	@ModifyExpressionValue(method = "runTick", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/DeltaTracker$Timer;advanceGameTime(J)I"))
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

	@WrapWithCondition(method = "runTick", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/MouseHandler;handleAccumulatedMovement()V"))
	private boolean ephemera$beforeMouseMovement(MouseHandler handler) {
		Minecraft mc = (Minecraft) (Object) this;
		if (EphemeraPacerRuntime.prepareLateMouse(mc)) {
			ephemera$pendingMouse = handler;
			return false;
		}
		EphemeraPacerRuntime.beforeMouseMovement(mc);
		VisualsDiagnostics.onMouseSample(mc);
		return true;
	}

	// The surface wait ends before advanceRealTime, even when acquisition failed.
	// RETURN also covers an already acquired surface that skips the whole update.
	@Inject(method = "renderFrame", at = {
		@At(value = "INVOKE", target = "Lnet/minecraft/client/DeltaTracker$Timer;advanceRealTime(J)V"),
		@At("RETURN")
	})
	private void ephemera$consumeLateMouse(CallbackInfo ci) {
		MouseHandler handler = ephemera$pendingMouse;
		if (handler != null) {
			ephemera$pendingMouse = null;
			Minecraft mc = (Minecraft) (Object) this;
			EphemeraPacerRuntime.refreshLateMouse(mc);
			VisualsDiagnostics.onMouseSample(mc);
			handler.handleAccumulatedMovement();
		}
	}

	@Inject(method = "renderFrame", at = @At("TAIL"))
	private void ephemera$onRenderFrameEnd(boolean advanceGameTime, CallbackInfo ci) {
		EphemeraPacerRuntime.onRenderFrameEnd();
	}
}
