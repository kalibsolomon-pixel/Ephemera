package com.ephemera.mixin.client.gui;

import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.backend.GlDxgiAsyncPresenter;
import com.ephemera.render.gui.HudPacer;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Skips the HUD extraction of frames that reuse the previous HUD (see {@link HudPacer}) and times render/extract phases for stall diagnostics. */
@Mixin(GameRenderer.class)
abstract class GameRendererHudPaceMixin {
	@Unique private long ephemera$extractStartNs;
	@Unique private long ephemera$renderStartNs;
	@Unique private long ephemera$renderStartCycles;

	@Inject(method = "extract", at = @At("HEAD"))
	private void ephemera$beginExtractDiag(DeltaTracker delta, boolean inWorld, CallbackInfo ci) {
		ephemera$extractStartNs = FrameStallDiagnostics.isEnabled() ? System.nanoTime() : 0L;
	}

	@Inject(method = "extract", at = @At("RETURN"))
	private void ephemera$endExtractDiag(DeltaTracker delta, boolean inWorld, CallbackInfo ci) {
		long start = ephemera$extractStartNs;
		ephemera$extractStartNs = 0L;
		if (start != 0L) {
			FrameStallDiagnostics.addExtractNs(System.nanoTime() - start);
		}
	}

	@Inject(method = "render", at = @At("HEAD"))
	private void ephemera$beginRenderDiag(CallbackInfo ci) {
		ephemera$renderStartNs = FrameStallDiagnostics.isEnabled() ? System.nanoTime() : 0L;
		ephemera$renderStartCycles = ephemera$renderStartNs != 0L && GlDxgiAsyncPresenter.ownsCurrentFrame()
			? Win32DisplayRuntime.renderThreadCyclesFast() : 0L;
	}

	@Inject(method = "renderLevel", at = @At("HEAD"), require = 0)
	private void ephemera$beginWorldDiag(CallbackInfo ci) {
		if (ephemera$renderStartNs != 0L) FrameStallDiagnostics.beginWorld(System.nanoTime());
	}

	@Inject(method = "renderLevel", at = @At("RETURN"), require = 0)
	private void ephemera$endWorldDiag(CallbackInfo ci) {
		if (ephemera$renderStartNs != 0L) FrameStallDiagnostics.endWorld(System.nanoTime());
	}

	@Inject(method = "render", at = @At("RETURN"))
	private void ephemera$endRenderDiag(CallbackInfo ci) {
		long start = ephemera$renderStartNs;
		ephemera$renderStartNs = 0L;
		if (start != 0L) {
			long elapsed = System.nanoTime() - start;
			FrameStallDiagnostics.addRenderNs(elapsed);
			if (elapsed >= 2_000_000L && ephemera$renderStartCycles != 0L) {
				FrameStallDiagnostics.recordRenderCycles(Win32DisplayRuntime.renderThreadCyclesFast() - ephemera$renderStartCycles);
			}
		}
	}

	@WrapOperation(
		method = "extract",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Gui;extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V")
	)
	private void ephemera$paceHud(Gui gui, DeltaTracker delta, boolean inWorld, boolean resourcesLoaded, Operation<Void> original) {
		long start = ephemera$extractStartNs != 0L ? System.nanoTime() : 0L;
		HudPacer.extract(Minecraft.getInstance(), gui, delta, inWorld, resourcesLoaded, original);
		if (start != 0L) FrameStallDiagnostics.addHudExtractNs(System.nanoTime() - start);
	}
}
