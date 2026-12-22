package com.ephemera.render.backend;

import com.mojang.blaze3d.buffers.GpuFence;

/**
 * Reusable timeline-semaphore {@link GpuFence} shared across every {@code createFence()} call
 * within the same {@code VulkanCommandEncoder} submit index. Because timeline values do not own
 * per-fence native handles, {@link #close()} is a no-op so closing one caller's fence never
 * prematurely marks another caller's fence as complete.
 */
public final class VulkanSharedFence implements GpuFence, SubmitIndexedFence {
	private final VulkanEncoderBridge encoder;
	private final long submitIndex;
	private boolean completed;

	public VulkanSharedFence(VulkanEncoderBridge encoder, long submitIndex) {
		this.encoder = encoder;
		this.submitIndex = submitIndex;
	}

	@Override
	public long ephemera$submitIndex() {
		return this.submitIndex;
	}

	@Override
	public long ephemera$knownCompletedSubmit() {
		return this.encoder.ephemera$completedSubmitIndex();
	}

	@Override
	public boolean awaitCompletion(long timeoutNs) {
		if (!this.completed) {
			this.completed = this.encoder.ephemera$awaitSubmitCompletion(this.submitIndex, timeoutNs);
		}
		return this.completed;
	}

	@Override
	public void close() {
		// Shared immutable timeline fence: no native handle to free, and closing one handle must
		// not alter completion visibility for other buffer pools awaiting the same submit index.
	}
}
