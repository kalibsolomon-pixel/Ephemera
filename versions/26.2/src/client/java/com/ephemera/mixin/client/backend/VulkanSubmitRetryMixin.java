package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.backend.VulkanEncoderBridge;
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
		// Only segment vanilla's five-second retirement wait. Preserve other callers' budgets.
		if (timeoutNs != 5_000_000_000L) return wait.call(encoder, index, timeoutNs);
		// A counter recheck can see completion after a native timeout. Never leave a
		// multi-second blind spot after the first miss, including during the final retry.
		for (int attempt = 0; attempt < 2; attempt++) {
			long remaining = attempt == 0 ? timeoutNs : 1_000_000_000L;
			while (remaining > 0) {
				long slice = Math.min(remaining, 16_000_000L);
				if (wait.call(encoder, index, slice)) {
					if (attempt != 0) EphemeraCommon.LOGGER.info("Vulkan frame submit {} completed on retry", index);
					return true;
				}
				remaining -= slice;
			}
			// Check the real timeline once more at the boundary. Never infer success
			// merely from the worker having issued the submit or the queue being empty.
			long completed = encoder instanceof VulkanEncoderBridge bridge
				? bridge.ephemera$pollCompletedSubmitIndex() : Long.MIN_VALUE;
			if (completed >= index) return true;
			if (attempt == 0) {
				EphemeraCommon.LOGGER.warn("Vulkan frame submit {} timed out after 5000 ms (counter {}), retrying for up to 1 s",
					index, completed);
			} else {
				EphemeraCommon.LOGGER.error("Vulkan frame submit {} still incomplete after retry (counter {})", index, completed);
			}
		}
		return false;
	}
}
