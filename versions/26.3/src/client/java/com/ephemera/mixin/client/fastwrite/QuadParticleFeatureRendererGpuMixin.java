package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.instancing.InstancedGpu;
import com.ephemera.render.instancing.ParticleGpuFrame;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.commands.RenderPass;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Draws tick-snapshotted GPU particle runs in place of their CPU quads (26.3+): each layer keeps its
 * vanilla position, and within a layer each submit's CPU quads and GPU run keep submit order.
 */
@Mixin(QuadParticleFeatureRenderer.class)
abstract class QuadParticleFeatureRendererGpuMixin {
	@Unique private static final boolean EPHEMERA$DRAW_HOOK = ParticleGpuFrame.markDrawHookPresent();

	@WrapOperation(
		method = "executeGroup",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/feature/QuadParticleFeatureRenderer;drawLayers(Lnet/minecraft/client/renderer/StagedVertexBuffer;Lnet/minecraft/client/renderer/feature/QuadParticleFeatureRenderer$PreparedGroup;Lcom/mojang/renderpearl/api/commands/RenderPass;Lnet/minecraft/client/renderer/oit/OitStage;)V"
		)
	)
	private void ephemera$drawLayersWithGpuRuns(StagedVertexBuffer staged, QuadParticleFeatureRenderer.PreparedGroup group,
			RenderPass pass, OitStage stage, Operation<Void> original,
			@Local(argsOnly = true) List<QuadParticleFeatureRenderer.Submit> submits) {
		if (!InstancedGpu.drawParticleLayers(staged, group.layers(), group.textures(), pass, stage, submits)) {
			original.call(staged, group, pass, stage);
		}
	}

	@Inject(method = "finishExecute", at = @At("HEAD"))
	private void ephemera$fenceGpuParticles(FeatureFrameContext context, CallbackInfo ci) {
		InstancedGpu.finishParticles();
	}
}
