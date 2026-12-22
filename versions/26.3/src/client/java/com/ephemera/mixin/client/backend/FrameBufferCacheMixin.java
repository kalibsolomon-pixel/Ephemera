package com.ephemera.mixin.client.backend;

import com.ephemera.core.render.FramebufferLookup;
import com.ephemera.render.backend.DispatchSettings;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.opengl.DirectStateAccess;
import com.mojang.renderpearl.backend.opengl.FrameBufferAttachment;
import com.mojang.renderpearl.backend.opengl.FrameBufferCache;
import java.util.List;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(FrameBufferCache.class)
abstract class FrameBufferCacheMixin {
	// The three-argument overload delegates here with mipOffset = 0. Cache the effective mip levels.
	@Unique private final FramebufferLookup ephemera$recentFramebuffers = new FramebufferLookup();

	@Inject(method = "getFbo(Lcom/mojang/renderpearl/backend/opengl/DirectStateAccess;Ljava/util/List;"
		+ "Lcom/mojang/renderpearl/backend/opengl/FrameBufferAttachment;I)I", at = @At("HEAD"), cancellable = true)
	private void ephemera$findSingleColorFbo(DirectStateAccess access, List<FrameBufferAttachment> colors,
			FrameBufferAttachment depth, int mipOffset, CallbackInfoReturnable<Integer> cir) {
		if (!DispatchSettings.glDispatch() || colors.size() != 1) return;
		int depthId = depth == null ? 0 : depth.glId();
		// Vanilla distinguishes an absent depth attachment from a present GL name of zero.
		if (!FramebufferLookup.cacheableDepth(depth != null, depthId, mipOffset)) return;
		FrameBufferAttachment color = colors.getFirst();
		int cached = ephemera$recentFramebuffers.find(color == null ? 0 : color.glId(),
			color == null ? 0 : color.fboMipLevel() + mipOffset, depthId,
			depth == null ? 0 : depth.fboMipLevel());
		if (cached != 0) cir.setReturnValue(cached);
	}

	@Inject(method = "getFbo(Lcom/mojang/renderpearl/backend/opengl/DirectStateAccess;Ljava/util/List;"
		+ "Lcom/mojang/renderpearl/backend/opengl/FrameBufferAttachment;I)I", at = @At("RETURN"))
	private void ephemera$rememberSingleColorFbo(DirectStateAccess access, List<FrameBufferAttachment> colors,
			FrameBufferAttachment depth, int mipOffset, CallbackInfoReturnable<Integer> cir) {
		if (!DispatchSettings.glDispatch() || colors.size() != 1) return;
		int depthId = depth == null ? 0 : depth.glId();
		if (!FramebufferLookup.cacheableDepth(depth != null, depthId, mipOffset)) return;
		FrameBufferAttachment color = colors.getFirst();
		ephemera$recentFramebuffers.remember(color == null ? 0 : color.glId(),
			color == null ? 0 : color.fboMipLevel() + mipOffset, depthId,
			depth == null ? 0 : depth.fboMipLevel(), cir.getReturnValueI());
	}

	@WrapOperation(method = "destroyFbo", at = @At(value = "INVOKE",
		target = "Lcom/mojang/renderpearl/backend/opengl/GlStateManager;_glDeleteFramebuffers(I)V"))
	private void ephemera$forgetDeletedFbo(int framebuffer, Operation<Void> original) {
		ephemera$recentFramebuffers.remove(framebuffer);
		original.call(framebuffer);
	}
}
