package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.backend.VulkanPipelineCacheStore;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vulkan.VulkanRenderPipeline;
import java.nio.LongBuffer;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Feeds Ephemera's shared, disk-persisted {@code VkPipelineCache} into vanilla
 * {@code VulkanRenderPipeline.compile} (which passes {@code VK_NULL_HANDLE} by default),
 * eliminating repeat shader/ISA pipeline compilation hitches across sessions and dimensions.
 */
@Mixin(VulkanRenderPipeline.class)
abstract class VulkanRenderPipelineCacheMixin {
	@WrapOperation(
		method = "compile",
		at = @At(
			value = "INVOKE",
			target = "Lorg/lwjgl/vulkan/VK12;vkCreateGraphicsPipelines(Lorg/lwjgl/vulkan/VkDevice;JLorg/lwjgl/vulkan/VkGraphicsPipelineCreateInfo$Buffer;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"
		)
	)
	private static int ephemera$useSharedPipelineCache(
		VkDevice device,
		long pipelineCache,
		VkGraphicsPipelineCreateInfo.Buffer createInfos,
		VkAllocationCallbacks allocator,
		LongBuffer pipelines,
		Operation<Integer> original
	) {
		long cache = pipelineCache;
		if (cache == 0L && EphemeraCommon.config().backendVulkanModernGpu) {
			cache = VulkanPipelineCacheStore.getOrCreate(device);
		}
		return original.call(device, cache, createInfos, allocator, pipelines);
	}
}
