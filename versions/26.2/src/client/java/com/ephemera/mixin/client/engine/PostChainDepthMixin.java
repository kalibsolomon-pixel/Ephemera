package com.ephemera.mixin.client.engine;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.resource.RenderTargetDescriptor;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.client.renderer.PostChainConfig;
import net.minecraft.client.renderer.PostPass;
import net.minecraft.resources.Identifier;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vanilla {@link PostChain#addToFrame} allocates every internal render target with a full-size
 * depth attachment even though standard post-processing passes (such as the 6-pass GUI menu
 * {@code blur} chain) neither read nor write depth. On a 2560x1440 screen that wastes a 14.7 MB
 * D32_FLOAT texture, a full-screen depth clear, a depth layout transition, and depth load/store
 * traffic on every GUI frame.
 *
 * <p>This mixin inspects the immutable pass list once at construction time and omits the depth
 * attachment for internal targets that are never read as depth inputs and never written by a
 * depth-using pipeline.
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
		int width, int height, boolean useDepth, Vector4fc clearColor, GpuFormat format,
		Operation<RenderTargetDescriptor> original,
		@Local Identifier targetId
	) {
		boolean needDepth = useDepth && ephemera$depthTargets != null && ephemera$depthTargets.contains(targetId);
		return original.call(width, height, needDepth, clearColor, format);
	}
}
