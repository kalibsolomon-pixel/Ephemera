package com.ephemera.mixin.client.engine;

import com.ephemera.visuals.VisualsDiagnostics;
import net.minecraft.client.KeyboardHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KeyboardHandler.class)
abstract class KeyboardTimingMixin {
	@Inject(method = "keyPress", at = @At("HEAD"))
	private void ephemera$countDispatch(CallbackInfo ci) {
		var probe = VisualsDiagnostics.inputProbe();
		if (probe != null) probe.keyEvent();
	}
}
