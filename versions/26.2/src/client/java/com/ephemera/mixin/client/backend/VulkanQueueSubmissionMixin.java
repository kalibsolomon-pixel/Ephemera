package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.VulkanDxgiAsyncPresenter;
import com.ephemera.render.backend.VulkanNvDxgiHeartbeat;
import com.ephemera.render.backend.VulkanSubmissionSingleStage;
import com.ephemera.render.backend.VulkanSubmitGuard;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import java.util.List;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSubmitInfo2;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Permits appending a wait semaphore onto stage 0 of a single-stage {@code VulkanQueue$Submission}
 * (when stage 0 has no signals yet) without opening a second {@code SubmitStage} or closing the
 * frame's active {@code VkCommandBuffer}.
 */
// Split so the version rename of the outer class also reaches the nested class name.
@Mixin(targets = "com.mojang.blaze3d.vulkan.VulkanQueue" + "$Submission")
abstract class VulkanQueueSubmissionMixin implements VulkanSubmissionSingleStage {
	@Shadow private boolean closed;
	@Shadow @Final private ReferenceArrayList<?> stages;
	@Shadow public abstract void waitSemaphore(long semaphore, long value, long stageMask);

	@Unique private boolean ephemera$coalesceWait;
	@Unique private boolean ephemera$hasSignals;
	@Unique private boolean ephemera$submitFailed;

	@Inject(method = "close", at = @At("HEAD"), cancellable = true)
	private void ephemera$skipDuplicateClose(CallbackInfo ci) {
		// Vanilla Submission.close() does not check `closed` on entry; if a direct submit threw
		// and VulkanCommandEncoder retained the builder, destroy() must not submit it a second time.
		if (this.closed || this.ephemera$submitFailed) {
			ci.cancel();
		}
	}

	@Inject(method = "signalSemaphore", at = @At("HEAD"))
	private void ephemera$noteSignal(long semaphore, long value, long stageMask, CallbackInfo ci) {
		ephemera$hasSignals = true;
	}

	@Redirect(
		method = "waitSemaphore",
		at = @At(value = "INVOKE", target = "Ljava/util/List;isEmpty()Z", ordinal = 0)
	)
	private boolean ephemera$allowSingleStageWait(List<?> commandBuffers) {
		if (ephemera$coalesceWait && stages.size() == 1 && !ephemera$hasSignals) {
			return true;
		}
		return commandBuffers.isEmpty();
	}

	@WrapOperation(
		method = "close",
		at = @At(
			value = "INVOKE",
			target = "Lorg/lwjgl/vulkan/KHRSynchronization2;vkQueueSubmit2KHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkSubmitInfo2$Buffer;J)I"
		)
	)
	private int ephemera$checkSubmitResult(VkQueue queue, VkSubmitInfo2.Buffer submits, long fence,
										   Operation<Integer> original) {
		boolean onRenderThread = RenderSystem.isOnRenderThread();
		boolean timeSubmit = FrameStallDiagnostics.isEnabled() && onRenderThread;
		long t0 = timeSubmit ? System.nanoTime() : 0L;
		int res;
		try {
			res = VulkanSubmitGuard.submit(() -> original.call(queue, submits, fence));
		} catch (Throwable t) {
			this.ephemera$submitFailed = true;
			this.closed = true;
			throw t;
		} finally {
			if (timeSubmit) {
				FrameStallDiagnostics.addSubmitNs(System.nanoTime() - t0);
			}
		}
		if (res == VK10.VK_SUCCESS && onRenderThread && VulkanNvDxgiHeartbeat.isRequested()
				&& VulkanDxgiAsyncPresenter.isActive()) {
			VulkanNvDxgiHeartbeat.noteGraphicsSubmit();
		}
		return res;
	}

	@Override
	public boolean ephemera$tryPrependWaitSemaphore(long semaphore, long value, long stageMask) {
		if (closed || ephemera$hasSignals || stages.size() != 1) {
			return false;
		}
		ephemera$coalesceWait = true;
		try {
			waitSemaphore(semaphore, value, stageMask);
		} finally {
			ephemera$coalesceWait = false;
		}
		return stages.size() == 1;
	}

	@Override
	public void ephemera$abandonSubmission() {
		this.ephemera$submitFailed = true;
		this.closed = true;
	}
}
