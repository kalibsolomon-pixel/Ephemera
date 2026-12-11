package com.ephemera.mixin.client.backend;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanRenderPipeline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(VulkanDevice.class)
public interface VulkanDevicePipelineInvoker {
	@Invoker("getOrCompilePipeline")
	VulkanRenderPipeline ephemera$invokeGetOrCompilePipeline(RenderPipeline pipeline);
}
