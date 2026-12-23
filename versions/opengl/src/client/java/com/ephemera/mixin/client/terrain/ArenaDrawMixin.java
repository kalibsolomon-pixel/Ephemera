package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.SectionFrame;
import com.ephemera.render.terrain.TerrainShaders;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.textures.GpuSampler;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkSectionsToRender.class)
abstract class ArenaDrawMixin {
	@Inject(method = "renderGroup", at = @At("HEAD"), cancellable = true)
	private void ephemera$drawArenas(ChunkSectionLayerGroup group, GpuSampler sampler, CallbackInfo ci) {
		if (group == ChunkSectionLayerGroup.OPAQUE && SectionFrame.drawOpaque((ChunkSectionsToRender) (Object) this, sampler)) ci.cancel();
	}

	@WrapOperation(method = "renderGroup", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;pipeline()Lcom/mojang/blaze3d/pipeline/RenderPipeline;"))
	private RenderPipeline ephemera$pipeline(ChunkSectionLayer layer, Operation<RenderPipeline> original, @Local(argsOnly = true) GpuSampler sampler) {
		RenderPipeline pipeline = original.call(layer);
		return pipeline == layer.pipeline() ? TerrainShaders.of(layer, sampler) : pipeline;
	}
}
