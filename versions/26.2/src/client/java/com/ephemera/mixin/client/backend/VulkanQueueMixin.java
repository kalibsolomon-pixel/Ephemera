package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.VulkanAsyncPresenter;
import com.ephemera.render.backend.VulkanQueueWait;
import com.mojang.blaze3d.vulkan.VulkanQueue;
import org.lwjgl.vulkan.VkQueue;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ensures any in-flight asynchronous {@code vkQueuePresentKHR} has finished before
 * {@code VulkanQueue.waitIdle()} touches the queue, and replaces vanilla's unbounded
 * result-discarding {@code vkQueueWaitIdle} with a bounded fence wait that fails cleanly
 * instead of freezing forever or authorizing destruction of live Vulkan resources.
 */
@Mixin(VulkanQueue.class)
abstract class VulkanQueueMixin {
	@Shadow @Final private VkQueue vkQueue;

	@Inject(method = "waitIdle", at = @At("HEAD"), cancellable = true)
	private void ephemera$awaitAsyncPresentBeforeWaitIdle(CallbackInfo ci) {
		VulkanAsyncPresenter.awaitIdle();
		if (VulkanAsyncPresenter.isWorkerTimedOut()) {
			throw new IllegalStateException("Skipping VulkanQueue.waitIdle after async Vulkan worker timeout");
		}
		VulkanQueueWait.Result res = VulkanQueueWait.waitQueueBounded(
			this.vkQueue != null ? this.vkQueue.getDevice() : null,
			this.vkQueue,
			null,
			VulkanQueueWait.TEARDOWN_WAIT_NS,
			"VulkanQueue.waitIdle"
		);
		if (res != VulkanQueueWait.Result.OK) {
			throw new IllegalStateException("Bounded VulkanQueue.waitIdle failed (" + res + ")");
		}
		ci.cancel();
	}
}
