package com.ephemera.mixin.client.backend;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanRenderPipeline;
import java.util.Map;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Eliminates the capturing {@code computeIfAbsent} lambda allocation on every hot-path
 * {@code VulkanDevice.getOrCompilePipeline} cache hit (~33 MiB/20s on live PvP servers).
 */
@Mixin(VulkanDevice.class)
abstract class VulkanDevicePipelineCacheFastMixin {
	@Shadow @Final private Map<RenderPipeline, VulkanRenderPipeline> pipelineCache;

	@WrapMethod(method = "getOrCompilePipeline")
	private VulkanRenderPipeline ephemera$fastGetPipeline(
		RenderPipeline pipeline, Operation<VulkanRenderPipeline> original
	) {
		VulkanRenderPipeline cached = this.pipelineCache.get(pipeline);
		return cached != null ? cached : original.call(pipeline);
	}
}
