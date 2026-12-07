package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.VulkanPipelineCacheStore;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Persists and cleanly destroys Ephemera's shared {@code VkPipelineCache} right before the
 * {@link VulkanDevice} shuts down.
 */
@Mixin(VulkanDevice.class)
abstract class VulkanDevicePipelineCacheSaveMixin {
	@Shadow
	public abstract VkDevice vkDevice();

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$saveAndDestroyPipelineCache(CallbackInfo ci) {
		VulkanPipelineCacheStore.saveAndDestroy(this.vkDevice());
	}
}
