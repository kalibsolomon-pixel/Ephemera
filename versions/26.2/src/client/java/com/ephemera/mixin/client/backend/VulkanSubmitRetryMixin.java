package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Backport the 26.4 frame retirement retry without extending fence polls or pre-input waits. */
@Mixin(VulkanCommandEncoder.class)
abstract class VulkanSubmitRetryMixin {
	@WrapOperation(method = "submit", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/vulkan/VulkanCommandEncoder;awaitSubmitCompletion(JJ)Z"))
	boolean ephemera$awaitFrame(VulkanCommandEncoder encoder, long index, long timeoutNs, Operation<Boolean> wait) {
		// Some five-second timeouts complete on an immediate counter recheck.
		// A short first wait makes the normal counter check run again within one
		// 60 Hz frame. Keep the original timeout budget and the final 26.4 retry.
		long first = Math.min(timeoutNs, 16_000_000L);
		if (wait.call(encoder, index, first)) return true;
		if (first == timeoutNs) return false;
		if (wait.call(encoder, index, timeoutNs - first)) return true;
		// Re-enter the normal wait so it checks worker errors and the timeline counter again.
		// Never submit the commands twice or recycle the pool on an unconfirmed completion.
		EphemeraCommon.LOGGER.warn("Vulkan frame submit {} timed out after {} ms, retrying for up to 1 s",
			index, timeoutNs / 1_000_000L);
		boolean complete = wait.call(encoder, index, 1_000_000_000L);
		if (complete) {
			EphemeraCommon.LOGGER.info("Vulkan frame submit {} completed on retry", index);
		} else {
			EphemeraCommon.LOGGER.error("Vulkan frame submit {} still incomplete after retry", index);
		}
		return complete;
	}
}
