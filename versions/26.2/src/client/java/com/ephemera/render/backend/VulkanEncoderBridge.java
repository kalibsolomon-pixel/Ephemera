package com.ephemera.render.backend;

import com.ephemera.core.config.EphemeraConfig;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Duck bridge mixed into {@code VulkanCommandEncoder} so Ephemera's modern Vulkan synchronization
 * and {@code VK_EXT_mesh_shader} terrain engine can record compute dispatches and narrow barriers
 * into the active command buffer cleanly.
 */
public interface VulkanEncoderBridge {
	VulkanDevice ephemera$device();

	VkCommandBuffer ephemera$commandBuffer();

	/** Flushes any deferred transfer or graphics barriers on the current command buffer. */
	void ephemera$flushBarriers();

	/** Marks that a transfer write occurred on the current command buffer (deferred barrier). */
	void ephemera$markTransferWrite();

	/**
	 * Records a buffer transfer write that reads only fresh staging memory. Call before recording
	 * the copy: a range that overlaps a pending transfer or a tracked graphics read is synchronized
	 * first, and unlike {@link #ephemera$markTransferWrite()} later disjoint transfers keep coalescing.
	 */
	default void ephemera$recordBufferTransferWrite(long buffer, long offset, long length) {
		ephemera$markTransferWrite();
	}

	/** Records a graphics-stage buffer read so disjoint buffer transfers can skip premature graphics barriers. */
	void ephemera$recordGraphicsBufferRead(long bufferHandle, long offset, long length);

	/** Marks an untracked graphics read (raw command buffer or fallback descriptor path), failing closed. */
	void ephemera$markUntrackedGraphicsRead();

	/** Emits a narrow barrier from compute shader SSBO/indirect writes to mesh shader + draw indirect reads. */
	void ephemera$barrierComputeToMeshDraw();

	/**
	 * Writes the end-of-frame hardware GPU timestamp into {@code cmd} right before the swapchain
	 * blit command buffer closes, capturing full-frame GPU execution including the blit.
	 */
	void ephemera$writeFrameEndTimestamp(VkCommandBuffer cmd);

	/**
	 * Performs pre-input Vulkan low-latency synchronization (Reflex JIT delay or Ultra 1-frame sync)
	 * before fresh input polling and frame extraction. Returns {@code true} if the render thread waited.
	 */
	boolean ephemera$awaitPreFrameLowLatency(EphemeraConfig.VulkanLowLatencyMode mode, boolean nextFrameIsTick);

	/** Queries or waits for {@code submitIndex} completion on the encoder's timeline semaphore. */
	boolean ephemera$awaitSubmitCompletion(long submitIndex, long timeoutNs);

	/** Timeline value the commands recorded now will signal when submitted. */
	default long ephemera$currentSubmitIndex() {
		return Long.MAX_VALUE;
	}

	/** Newest submit known to have completed, without asking the GPU. */
	default long ephemera$completedSubmitIndex() {
		return Long.MIN_VALUE;
	}

	/** Newest completed submit after reading the timeline semaphore once. */
	default long ephemera$pollCompletedSubmitIndex() {
		return ephemera$completedSubmitIndex();
	}

	/** Submits the current {@code submit()} call keeps in flight, chosen once at its start. */
	default long ephemera$submitWaitDepth() {
		return com.ephemera.core.render.SubmitDepth.VANILLA;
	}

	/** Timeline semaphore signaled by {@code VulkanCommandEncoder.submit()} on submit completion. */
	default long ephemera$submitSemaphore() {
		return 0L;
	}

	/** Finishes suspended render passes, pending clears, and deferred barriers before external blit. */
	default void ephemera$prepareForBlit() {
		ephemera$flushBarriers();
	}

	/**
	 * Attempts to attach a wait semaphore onto stage 0 of the current submission without closing
	 * the active command buffer (single-stage submit). Falls back to vanilla {@code waitSemaphore}
	 * and returns {@code false} if stage 0 cannot accept the wait.
	 */
	default boolean ephemera$waitSemaphoreSingleStage(long semaphore, long value, long stageMask) {
		return false;
	}

	/**
	 * Non-blocking check whether at least two submitted frames remain incomplete on the GPU.
	 * Used to engage Radeon Anti-Lag 2 only when a GPU submission queue is actually forming.
	 */
	default boolean ephemera$isGpuBacklogged() {
		return false;
	}
}
