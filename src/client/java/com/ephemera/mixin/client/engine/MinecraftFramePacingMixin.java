package com.ephemera.mixin.client.engine;

import com.ephemera.platform.Win32BufferedRawMouse;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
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
	@Unique private static final boolean EPHEMERA$GATE_POLL_EVENTS = Boolean.getBoolean("ephemera.win32.gatePollEvents");
	@Unique private static final long EPHEMERA$POLL_HEARTBEAT_NS = 4_000_000L; // 250 Hz forced GLFW poll floor
	@Unique private MouseHandler ephemera$pendingMouse;
	@Unique private boolean ephemera$singleTick;
	@Unique private long ephemera$lastRealPollNs;

	@Inject(
		method = "run",
		at = @At(value = "INVOKE", target = "Lcom/mojang/jtracy/DiscontinuousFrame;start()V", shift = At.Shift.AFTER)
	)
	private void ephemera$onBeforeRunPollEvents(CallbackInfo ci) {
		EphemeraPacerRuntime.onBeforeInputPoll((Minecraft) (Object) this);
	}

	@WrapWithCondition(
		method = "run",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;pollEvents()V")
	)
	private boolean ephemera$gateEmptyPollEvents() {
		if (!EPHEMERA$GATE_POLL_EVENTS || !Win32DisplayRuntime.IS_WINDOWS) {
			return true;
		}
		Minecraft mc = (Minecraft) (Object) this;
		long now = System.nanoTime();
		if (mc.level != null
			&& mc.isWindowActive()
			&& mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed()
			&& !mc.isPaused()
			&& mc.gui.screen() == null
			&& mc.gui.overlay() == null
			&& Win32BufferedRawMouse.isActive()
			&& EphemeraPacerRuntime.isUncappedThroughputFrame()
			&& now - ephemera$lastRealPollNs < EPHEMERA$POLL_HEARTBEAT_NS
			&& !Win32DisplayRuntime.hasPendingWindowQueueInput()) {
			return false;
		}
		ephemera$lastRealPollNs = now;
		return true;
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
		EphemeraPacerRuntime.onGameTickRan();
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
