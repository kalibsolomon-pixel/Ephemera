package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.HudPacer;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Tells {@link HudPacer} when HUD code places something by the camera. */
@Mixin(GameRenderer.class)
abstract class GameRendererProjectionUseMixin {
	@Inject(method = "getProjectionMatrix", at = @At("HEAD"))
	private void ephemera$noteMatrixUse(float fov, CallbackInfoReturnable<Matrix4f> cir) {
		HudPacer.noteProjection();
	}
}
