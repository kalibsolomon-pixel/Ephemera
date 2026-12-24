package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.LegacyGlDxgiBridge;
import com.mojang.blaze3d.opengl.GlCommandEncoder;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.textures.GpuTextureView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Routes uncapped 1.21.11 OpenGL presentation blits through {@link LegacyGlDxgiBridge}, injecting
 * after vanilla's render-pass/format/usage/layer validation checks so every error invariant holds.
 */
@Mixin(GlCommandEncoder.class)
abstract class GlCommandEncoderDxgiMixin {
	@Inject(
		method = "presentTexture",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/opengl/GlStateManager;_disableScissorTest()V"),
		cancellable = true
	)
	private void ephemera$asyncDxgiPresentTexture(GpuTextureView textureView, CallbackInfo ci) {
		int w = textureView.getWidth(0);
		int h = textureView.getHeight(0);
		if (LegacyGlDxgiBridge.tryPresentTexture(textureView, () -> {
			GlStateManager._disableScissorTest();
			GlStateManager._viewport(0, 0, w, h);
			GlStateManager._depthMask(true);
			GlStateManager._colorMask(true, true, true, true);
		})) {
			ci.cancel();
		}
	}
}
