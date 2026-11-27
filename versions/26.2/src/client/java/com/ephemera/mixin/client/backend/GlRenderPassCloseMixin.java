package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.GlRenderPassPool;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassBackend;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Releases pooled {@code GlRenderPass} backing storage strictly when its owning frontend
 * {@link RenderPass} finishes closing, preventing cross-wrapper premature release.
 */
@Mixin(RenderPass.class)
abstract class GlRenderPassCloseMixin {
	@Shadow @Final private RenderPassBackend backend;

	@Inject(method = "close", at = @At("TAIL"))
	private void ephemera$releaseClosedPass(CallbackInfo ci) {
		if (this.backend instanceof GlRenderPassPool.Releasable releasable) {
			releasable.ephemera$releasePassStorage();
		}
	}
}
