package com.ephemera.mixin.client.engine;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.resource.RenderTargetDescriptor;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.client.renderer.PostChainConfig;
import net.minecraft.client.renderer.PostPass;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * MC 26.3 counterpart of {@code PostChainDepthMixin}: omits {@code TextureProperties.DEFAULT_DEPTH}
 * for internal {@link PostChain} targets that no pass reads as depth and no pass writes with a
 * depth-using pipeline (such as the GUI menu {@code blur} chain's {@code swap} target).
 */
@Mixin(PostChain.class)
abstract class PostChainDepthMixin {
	@Shadow @Final private List<PostPass> passes;
	@Shadow @Final private Map<Identifier, PostChainConfig.InternalTarget> internalTargets;

	@Unique private Set<Identifier> ephemera$depthTargets;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void ephemera$classifyDepthTargets(CallbackInfo ci) {
		if (internalTargets == null || internalTargets.isEmpty() || passes == null) {
			return;
		}
		Set<Identifier> needed = null;
		for (int i = 0, n = passes.size(); i < n; i++) {
			PostPassAccessor pass = (PostPassAccessor) passes.get(i);
			Identifier outId = pass.ephemera$outputTargetId();
			if (internalTargets.containsKey(outId) && pass.ephemera$pipeline().wantsDepthTexture()) {
				if (needed == null) {
					needed = new HashSet<>(4);
				}
				needed.add(outId);
			}
			List<PostPass.Input> inputs = pass.ephemera$inputs();
			for (int j = 0, m = inputs.size(); j < m; j++) {
				if (inputs.get(j) instanceof PostPass.TargetInput targetInput
						&& targetInput.depthBuffer()
						&& internalTargets.containsKey(targetInput.targetId())) {
					if (needed == null) {
						needed = new HashSet<>(4);
					}
					needed.add(targetInput.targetId());
				}
			}
		}
		this.ephemera$depthTargets = needed;
	}

	@WrapOperation(
		method = "addToFrame",
		at = @At(value = "NEW", target = "com/mojang/blaze3d/resource/RenderTargetDescriptor")
	)
	private RenderTargetDescriptor ephemera$omitUnusedDepth(
		int width, int height,
		RenderTargetDescriptor.TextureProperties color,
		RenderTargetDescriptor.TextureProperties depth,
		Operation<RenderTargetDescriptor> original,
		@Local Identifier targetId
	) {
		RenderTargetDescriptor.TextureProperties effectiveDepth =
			(depth != null && ephemera$depthTargets != null && ephemera$depthTargets.contains(targetId))
				? depth : null;
		return original.call(width, height, color, effectiveDepth);
	}
}
