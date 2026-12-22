package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.GlRenderPassBridge;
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

	// Vanilla close is idempotent. A stale wrapper's second close must never park or clear
	// the backend now in use by a newer pass.
	@Inject(method = "close", at = @At(value = "INVOKE", target = "Ljava/lang/Runnable;run()V", shift = At.Shift.AFTER))
	private void ephemera$releaseClosedPass(CallbackInfo ci) {
		RenderPassBackend backend = this.backend;
		// Park the closed pass on its encoder, storage attached, for the next pass.
		if (GlRenderPassBridge.POOL_ENABLED && backend instanceof GlRenderPassBridge bridge && bridge.ephemera$tryParkForReuse()) {
			return;
		}
		if (backend instanceof GlRenderPassPool.Releasable releasable) {
			releasable.ephemera$releasePassStorage();
		}
	}
}
