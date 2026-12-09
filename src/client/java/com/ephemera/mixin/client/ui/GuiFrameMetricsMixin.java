package com.ephemera.mixin.client.ui;

import com.ephemera.render.gui.GuiSharedPoseStack;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.visuals.VisualsDiagnostics;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Scopes the reusable {@link GuiSharedPoseStack} strictly to vanilla's outer HUD extraction, and
 * samples the frame timestamp here only when the pacer's frame hooks are unavailable. Normally
 * {@link EphemeraPacerRuntime} samples at present cadence: HUD extraction runs before the Stage 2
 * pre-present wait, so sampling here would show the 20 Hz tick-frame early wake as a sawtooth.
 */
@Mixin(Gui.class)
public abstract class GuiFrameMetricsMixin {
	@Inject(method = "extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V", at = @At("HEAD"))
	private void ephemera$sampleFrame(DeltaTracker deltaTracker, boolean a, boolean b, CallbackInfo ci) {
		if (!EphemeraPacerRuntime.ownsFrameDiagnostics()) {
			VisualsDiagnostics.onFrame();
		}
		GuiSharedPoseStack.beginVanillaExtract();
	}

	@Inject(method = "extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V", at = @At("RETURN"))
	private void ephemera$endSharedPoseScope(DeltaTracker deltaTracker, boolean a, boolean b, CallbackInfo ci) {
		GuiSharedPoseStack.endVanillaExtract();
	}
}
