package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.VulkanEncoderBridge;
import com.ephemera.render.backend.VulkanSubmitGuard;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Unifies a 15-second monotonic wall-clock frame-retirement budget across all Vulkan Minecraft
 * versions (26.2-26.4.1), without altering zero-timeout fence polls or pre-input waits.
 */
@Mixin(VulkanCommandEncoder.class)
abstract class VulkanSubmitRetryMixin {
	@Unique
	private long ephemera$lastTimedOutSubmitIndex = Long.MIN_VALUE;

	@WrapOperation(method = "submit", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/vulkan/VulkanCommandEncoder;awaitSubmitCompletion(JJ)Z"))
	boolean ephemera$awaitFrame(VulkanCommandEncoder encoder, long index, long timeoutNs, Operation<Boolean> wait) {
		// On 26.4+, vanilla calls awaitSubmitCompletion(index, 1s) immediately after the 5s wait
		// returns false; skip that redundant second wait when we already waited the full 15 s.
		if (timeoutNs == VulkanSubmitGuard.VANILLA_FOLLOWUP_TIMEOUT_NS
			&& index == ephemera$lastTimedOutSubmitIndex) {
			ephemera$lastTimedOutSubmitIndex = Long.MIN_VALUE;
			return false;
		}
		// Only manage vanilla's five-second retirement wait. Preserve all other callers' budgets.
		if (timeoutNs != VulkanSubmitGuard.VANILLA_STALL_TIMEOUT_NS) {
			return wait.call(encoder, index, timeoutNs);
		}
		ephemera$lastTimedOutSubmitIndex = Long.MIN_VALUE;
		boolean done = VulkanSubmitGuard.awaitFrameRetirement(
			index,
			sliceNs -> wait.call(encoder, index, sliceNs),
			() -> encoder instanceof VulkanEncoderBridge bridge
				? bridge.ephemera$pollCompletedSubmitIndex()
				: Long.MIN_VALUE
		);
		if (!done) {
			ephemera$lastTimedOutSubmitIndex = index;
		}
		return done;
	}
}
