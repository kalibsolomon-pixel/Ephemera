package com.ephemera.core.render;

/**
 * Holds each submit's retirement task until that submit can no longer be read by the GPU.
 *
 * <p>The task pushed while finishing submit {@code s} runs {@link SubmitDepth#MAX} pushes later.
 * Every submit first waits for one at most {@code MAX} behind it, so {@code s} has completed.
 */
public final class RetireRing {
	private final Runnable[] slots = new Runnable[SubmitDepth.MAX];
	private int next;

	/** Stores {@code task} and runs the one it displaces. */
	public void push(Runnable task) {
		int slot = next;
		next = (slot + 1) % slots.length;
		Runnable due = slots[slot];
		slots[slot] = task;
		if (due != null) {
			due.run();
		}
	}

	/** Runs everything still held, oldest first. */
	public void drain() {
		for (int i = 0; i < slots.length; i++) {
			push(null);
		}
	}
}
