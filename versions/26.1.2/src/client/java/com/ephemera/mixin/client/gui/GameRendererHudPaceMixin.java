package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.HudPacer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.toasts.ToastManager;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Skips the HUD layout of frames that reuse the previous one (see {@link HudPacer}). */
@Mixin(GameRenderer.class)
abstract class GameRendererHudPaceMixin {
	@Inject(method = "extractGui", at = @At("RETURN"))
	private void ephemera$endLayout(CallbackInfo ci) {
		HudPacer.endLayout();
	}

	@WrapOperation(method = "extractGui", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/Gui;extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/DeltaTracker;)V"))
	private void ephemera$paceHud(Gui gui, GuiGraphicsExtractor graphics, DeltaTracker delta, Operation<Void> original) {
		Runnable layout = () -> original.call(gui, graphics, HudPacer.delta(delta));
		if (!HudPacer.reuse(Minecraft.getInstance(), delta, layout)) layout.run();
	}

	@WrapOperation(method = "extractGui", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/Gui;extractSavingIndicator(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/DeltaTracker;)V"))
	private void ephemera$paceSavingIndicator(Gui gui, GuiGraphicsExtractor graphics, DeltaTracker delta, Operation<Void> original) {
		if (!HudPacer.reusing()) original.call(gui, graphics, HudPacer.delta(delta));
	}

	@WrapOperation(method = "extractGui", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/Gui;extractDebugOverlay(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V"))
	private void ephemera$paceDebugOverlay(Gui gui, GuiGraphicsExtractor graphics, Operation<Void> original) {
		if (!HudPacer.reusing()) original.call(gui, graphics);
	}

	@WrapOperation(method = "extractGui", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/components/toasts/ToastManager;extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V"))
	private void ephemera$paceToasts(ToastManager toasts, GuiGraphicsExtractor graphics, Operation<Void> original) {
		if (!HudPacer.reusing()) original.call(toasts, graphics);
	}
}
