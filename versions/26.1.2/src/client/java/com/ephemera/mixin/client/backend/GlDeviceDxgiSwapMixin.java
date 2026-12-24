package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.LegacyGlDxgiBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Suppresses redundant {@code glfwSwapBuffers} in 26.1.2 when DXGI queued the current frame. */
@Mixin(targets = "com.mojang.blaze3d.opengl.GlDevice")
abstract class GlDeviceDxgiSwapMixin {
	@Inject(method = "presentFrame", at = @At("HEAD"), cancellable = true)
	private void ephemera$skipNativeSwapWhenDxgiPresented(CallbackInfo ci) {
		if (LegacyGlDxgiBridge.consumeDxgiPresented()) {
			ci.cancel();
		}
	}

	@Inject(method = "presentFrame", at = @At("RETURN"))
	private void ephemera$hideDxgiAfterNativeSwap(CallbackInfo ci) {
		LegacyGlDxgiBridge.afterNativeSwap();
	}
}
