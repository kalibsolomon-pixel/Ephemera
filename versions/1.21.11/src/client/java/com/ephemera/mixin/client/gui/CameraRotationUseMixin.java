package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.HudPacer;
import net.minecraft.client.Camera;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Tells {@link HudPacer} when HUD code places something by the camera. */
@Mixin(Camera.class)
abstract class CameraRotationUseMixin {
	@Inject(method = "rotation", at = @At("HEAD"))
	private void ephemera$noteRotationUse(CallbackInfoReturnable<Quaternionf> cir) {
		HudPacer.noteProjection();
	}
}
