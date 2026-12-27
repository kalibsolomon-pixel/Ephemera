package com.ephemera.mixin.client.backend;

import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.backend.VulkanModernCapabilities;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Iris 1.12.3 on 26.3 offers graphics pipeline libraries unconditionally. Apply the Windows
 * AMD exclusion used by newer Iris before device creation. Preserve all other feature sets
 * and any rejection already made by the underlying device condition.
 */
@Mixin(FeatureSet.class)
abstract class IrisPipelineLibraryMixin {
	@ModifyReturnValue(method = "checkCondition", at = @At("RETURN"))
	private boolean ephemera$checkIrisPipelineLibrary(boolean allowed, VkPhysicalDevice device) {
		FeatureSet set = (FeatureSet) (Object) this;
		if (!allowed || !Win32DisplayRuntime.IS_WINDOWS
			|| !"Iris graphics pipeline libraries".equals(set.name())
			|| !set.extensions().contains("VK_EXT_graphics_pipeline_library")) {
			return allowed;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.malloc(stack);
			VK10.vkGetPhysicalDeviceProperties(device, properties);
			return properties.vendorID() != VulkanModernCapabilities.VENDOR_AMD;
		}
	}
}
