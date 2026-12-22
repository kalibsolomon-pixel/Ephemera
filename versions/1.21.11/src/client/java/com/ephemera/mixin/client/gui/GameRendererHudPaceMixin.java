package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.HudPacer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.toasts.ToastManager;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Skips the HUD layout of frames that reuse the previous one (see {@link HudPacer}). */
@Mixin(GameRenderer.class)
abstract class GameRendererHudPaceMixin {
	@Inject(method = "render", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/render/GuiRenderer;render(Lcom/mojang/blaze3d/buffers/GpuBufferSlice;)V"))
	private void ephemera$endLayout(CallbackInfo ci) {
		HudPacer.endLayout();
	}

	@WrapOperation(method = "render", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/Gui;render(Lnet/minecraft/client/gui/GuiGraphics;Lnet/minecraft/client/DeltaTracker;)V"))
	private void ephemera$paceHud(Gui gui, GuiGraphics graphics, DeltaTracker delta, Operation<Void> original) {
		Runnable layout = () -> original.call(gui, graphics, HudPacer.delta(delta));
		if (!HudPacer.reuse(Minecraft.getInstance(), delta, layout)) layout.run();
	}

	@WrapOperation(method = "render", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/Gui;renderSavingIndicator(Lnet/minecraft/client/gui/GuiGraphics;Lnet/minecraft/client/DeltaTracker;)V"))
	private void ephemera$paceSavingIndicator(Gui gui, GuiGraphics graphics, DeltaTracker delta, Operation<Void> original) {
		if (!HudPacer.reusing()) original.call(gui, graphics, HudPacer.delta(delta));
	}

	@WrapOperation(method = "render", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/Gui;renderDebugOverlay(Lnet/minecraft/client/gui/GuiGraphics;)V"))
	private void ephemera$paceDebugOverlay(Gui gui, GuiGraphics graphics, Operation<Void> original) {
		if (!HudPacer.reusing()) original.call(gui, graphics);
	}

	@WrapOperation(method = "render", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/components/toasts/ToastManager;render(Lnet/minecraft/client/gui/GuiGraphics;)V"))
	private void ephemera$paceToasts(ToastManager toasts, GuiGraphics graphics, Operation<Void> original) {
		if (!HudPacer.reusing()) original.call(toasts, graphics);
	}
}
