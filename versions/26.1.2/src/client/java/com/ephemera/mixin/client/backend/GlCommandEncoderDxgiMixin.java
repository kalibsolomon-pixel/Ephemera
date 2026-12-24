package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.LegacyGlDxgiBridge;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.textures.GpuTextureView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Routes uncapped 26.1.2 OpenGL presentation blits through {@link LegacyGlDxgiBridge}. */
@Mixin(targets = "com.mojang.blaze3d.opengl.GlCommandEncoder")
abstract class GlCommandEncoderDxgiMixin {
	@Inject(method = "presentTexture", at = @At("HEAD"), cancellable = true)
	private void ephemera$asyncDxgiPresentTexture(GpuTextureView textureView, CallbackInfo ci) {
		if (textureView == null) {
			return;
		}
		int w = textureView.getWidth(0);
		int h = textureView.getHeight(0);
		if (LegacyGlDxgiBridge.tryPresentTexture(textureView, () -> {
			GlStateManager._disableScissorTest();
			GlStateManager._viewport(0, 0, w, h);
			GlStateManager._depthMask(true);
			GlStateManager._colorMask(15);
		})) {
			ci.cancel();
		}
	}
}
