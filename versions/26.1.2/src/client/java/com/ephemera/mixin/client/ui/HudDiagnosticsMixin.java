package com.ephemera.mixin.client.ui;

import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.ui.DiagnosticsHud;
import com.ephemera.visuals.VisualsDiagnostics;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The optional diagnostics overlay, on top of the game's own HUD. */
@Mixin(Gui.class)
abstract class HudDiagnosticsMixin {
	@Inject(method = "extractRenderState", at = @At("HEAD"))
	private void ephemera$frame(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker, CallbackInfo ci) {
		if (!EphemeraPacerRuntime.ownsFrameDiagnostics()) VisualsDiagnostics.onFrame();
	}

	@Inject(method = "extractRenderState", at = @At("TAIL"))
	private void ephemera$diagnosticsOverlay(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker, CallbackInfo ci) {
		DiagnosticsHud.render(graphics);
	}
}
