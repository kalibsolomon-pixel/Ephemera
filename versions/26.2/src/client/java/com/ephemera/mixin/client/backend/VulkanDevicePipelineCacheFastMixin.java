package com.ephemera.mixin.client.backend;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanRenderPipeline;
import java.util.Map;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Eliminates both the capturing {@code computeIfAbsent} lambda and {@code @WrapMethod}
 * {@code Operation} closure allocations on every hot-path {@code VulkanDevice.getOrCompilePipeline}
 * cache hit (~33 MiB/20s on live PvP servers).
 */
@Mixin(VulkanDevice.class)
abstract class VulkanDevicePipelineCacheFastMixin {
	@Shadow @Final private Map<RenderPipeline, VulkanRenderPipeline> pipelineCache;
	@Shadow @Final private ShaderSource defaultShaderSource;

	@Shadow
	private VulkanRenderPipeline compilePipeline(RenderPipeline pipeline, ShaderSource source) {
		throw new AssertionError();
	}

	/**
	 * @author Ephemera
	 * @reason Truly zero-allocation pipeline cache lookup on hit, exact {@code computeIfAbsent}
	 *         compile+insert semantics on miss.
	 */
	@Overwrite
	protected VulkanRenderPipeline getOrCompilePipeline(RenderPipeline pipeline) {
		VulkanRenderPipeline cached = this.pipelineCache.get(pipeline);
		if (cached != null) {
			return cached;
		}
		VulkanRenderPipeline compiled = this.compilePipeline(pipeline, this.defaultShaderSource);
		if (compiled != null) {
			this.pipelineCache.put(pipeline, compiled);
		}
		return compiled;
	}
}
