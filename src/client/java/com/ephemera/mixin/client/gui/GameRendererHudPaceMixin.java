package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.HudPacer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Skips the HUD extraction of frames that reuse the previous HUD (see {@link HudPacer}). */
@Mixin(GameRenderer.class)
abstract class GameRendererHudPaceMixin {
	@WrapOperation(
		method = "extract",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Gui;extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V")
	)
	private void ephemera$paceHud(Gui gui, DeltaTracker delta, boolean inWorld, boolean resourcesLoaded, Operation<Void> original) {
		Runnable extraction = () -> {
			HudPacer.extracting(true);
			try {
				original.call(gui, HudPacer.delta(delta), inWorld, resourcesLoaded);
			} finally {
				HudPacer.extracting(false);
			}
		};
		if (!HudPacer.skip(Minecraft.getInstance(), delta, inWorld && resourcesLoaded, extraction)) {
			extraction.run();
		}
	}
}
