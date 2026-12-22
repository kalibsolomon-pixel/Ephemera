package com.ephemera.core.render;

import java.util.Arrays;

/**
 * Lifetime of the binary semaphores handed to {@code vkAcquireNextImageKHR}.
 *
 * <p>An acquire may only use a semaphore with no pending signal or wait
 * (VUID-vkAcquireNextImageKHR-semaphore-01286 / -01779). A semaphore is busy from the moment it
 * is handed to an acquire until the submit that waits on it has completed on the GPU, or until a
 * drain has waited on it and idled the queue. Indices are handed out round-robin after the last
 * one, so the oldest waits are tried first. Render thread only.
 */
public final class AcquireSemaphorePool {
	private static final byte FREE = 0;
	private static final byte ACQUIRING = 1;
	private static final byte SIGNALED = 2;
	private static final byte WAITING = 3;

	private final byte[] states;
	private final long[] waitSubmits;
	private int cursor;

	public AcquireSemaphorePool(int count) {
		if (count <= 0) {
			throw new IllegalArgumentException("count must be positive");
		}
		states = new byte[count];
		waitSubmits = new long[count];
		cursor = count - 1;
	}

	public int size() {
		return states.length;
	}

	/**
	 * Next semaphore that can be passed to an acquire, or -1 when every one is still in use.
	 * {@code completedSubmit} is the newest submit known to have finished on the GPU.
	 */
	public int reserve(long completedSubmit) {
		int n = states.length;
		for (int i = 1; i <= n; i++) {
			int index = (cursor + i) % n;
			if (reusable(index, completedSubmit)) {
				states[index] = ACQUIRING;
				cursor = index;
				return index;
			}
		}
		return -1;
	}

	/**
	 * Next semaphore an acquire could use, without reserving it, or -1. Vanilla's synchronous
	 * acquire picks its own semaphore; {@link #vanillaCursorFor} steers it onto this one.
	 */
	public int nextFree(long completedSubmit) {
		int n = states.length;
		for (int i = 1; i <= n; i++) {
			int index = (cursor + i) % n;
			if (reusable(index, completedSubmit)) {
				return index;
			}
		}
		return -1;
	}

	/** Result of the acquire that used {@code index}. A failed acquire leaves it unsignaled. */
	public void acquired(int index, boolean signaled) {
		check(index);
		if (states[index] != ACQUIRING) {
			throw new IllegalStateException("Semaphore " + index + " was not acquiring");
		}
		states[index] = signaled ? SIGNALED : FREE;
	}

	/**
	 * A submit waits on {@code index}. Also used for semaphores vanilla picked itself, so it
	 * accepts any state: the semaphore stays busy until {@code submitIndex} completes.
	 */
	public void waitedBy(int index, long submitIndex) {
		check(index);
		states[index] = WAITING;
		waitSubmits[index] = submitIndex;
	}

	/** The queue went idle after every pending acquire was waited on: nothing is in use. */
	public void idle() {
		Arrays.fill(states, FREE);
	}

	/** Moves the vanilla acquire cursor so its pre-increment lands on {@code index}. */
	public int vanillaCursorFor(int index) {
		check(index);
		return (index - 1 + states.length) % states.length;
	}

	public boolean busy(int index, long completedSubmit) {
		check(index);
		return !reusable(index, completedSubmit);
	}

	public int busyCount(long completedSubmit) {
		int busy = 0;
		for (int i = 0; i < states.length; i++) {
			if (!reusable(i, completedSubmit)) busy++;
		}
		return busy;
	}

	private boolean reusable(int index, long completedSubmit) {
		byte state = states[index];
		return state == FREE || (state == WAITING && waitSubmits[index] <= completedSubmit);
	}

	private void check(int index) {
		if (index < 0 || index >= states.length) {
			throw new IndexOutOfBoundsException("semaphore " + index);
		}
	}
}
