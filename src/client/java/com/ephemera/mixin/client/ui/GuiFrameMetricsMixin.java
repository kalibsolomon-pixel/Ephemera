package com.ephemera.mixin.client.ui;

import com.ephemera.render.gui.GuiBlitCache;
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
 * Scopes the reusable {@link GuiSharedPoseStack} strictly to vanilla's outer HUD extraction,
 * sweeps stale {@link GuiBlitCache} entries incrementally each frame, and samples the frame
 * timestamp here only when the pacer's frame hooks are unavailable. Uses non-cancellable
 * {@code @Inject} hooks instead of {@code @WrapMethod} so per-frame HUD extraction allocates
 * neither {@code Object[3]} varargs nor boxed {@code Boolean}s (~1.05 MB/6 s saved).
 */
@Mixin(Gui.class)
public abstract class GuiFrameMetricsMixin {
	@Inject(method = "extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V", at = @At("HEAD"))
	private void ephemera$beginHudExtract(DeltaTracker deltaTracker, boolean a, boolean b, CallbackInfo ci) {
		if (!EphemeraPacerRuntime.ownsFrameDiagnostics()) {
			VisualsDiagnostics.onFrame();
		}
		GuiBlitCache.onFrameStart();
		GuiSharedPoseStack.beginVanillaExtract();
	}

	@Inject(method = "extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V", at = @At("RETURN"))
	private void ephemera$endHudExtract(DeltaTracker deltaTracker, boolean a, boolean b, CallbackInfo ci) {
		GuiSharedPoseStack.endVanillaExtract();
	}
}
