package com.ephemera.render.backend;

import com.mojang.blaze3d.buffers.GpuFence;

/**
 * Reusable OpenGL {@link GpuFence} shared across every {@code createFence()} call within the same
 * {@code GlCommandEncoder} submit index. Mirrors {@link VulkanSharedFence}: {@link #close()} is a
 * no-op so closing one caller's fence handle never affects other buffer pools awaiting the same
 * submit index.
 */
public final class GlSharedFence implements GpuFence, SubmitIndexedFence {
	private final GlEncoderBridge encoder;
	private final long submitIndex;
	private boolean completed;

	public GlSharedFence(GlEncoderBridge encoder, long submitIndex) {
		this.encoder = encoder;
		this.submitIndex = submitIndex;
	}

	/** At equality the submit still owns its slot. Only older indices have been recycled. */
	public static boolean retired(long next, long submit, int slots) {
		return next - submit > slots;
	}

	@Override
	public long ephemera$submitIndex() {
		return this.submitIndex;
	}

	@Override
	public boolean awaitCompletion(long timeoutNs) {
		if (!this.completed) {
			this.completed = this.encoder.ephemera$awaitSubmit(this.submitIndex, timeoutNs);
		}
		return this.completed;
	}

	@Override
	public void close() {
		// Shared per-submit fence: closing one caller's reference must not hide GPU completion
		// status from other pools awaiting the same submit index.
	}
}
