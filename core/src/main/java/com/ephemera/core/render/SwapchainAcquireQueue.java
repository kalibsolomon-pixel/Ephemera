package com.ephemera.core.render;

import java.util.function.IntConsumer;

/**
 * Swapchain images acquired ahead of the frames that will blit into them.
 *
 * <p>Single producer, single consumer. The render thread {@link #offer offers} an acquire with
 * its semaphore index when it queues the job; the present worker {@link #publish publishes}
 * results in the same order; the render thread {@link #poll polls} the oldest result when a frame
 * needs its image. A result slot is only reused after the render thread consumed it, because at
 * most {@link #CAPACITY} acquires are ever outstanding.
 */
public final class SwapchainAcquireQueue {
	public static final int CAPACITY = 4;
	private static final int MASK = CAPACITY - 1;

	private final int[] semaphores = new int[CAPACITY];
	private final boolean[] acquired = new boolean[CAPACITY];
	private final int[] results = new int[CAPACITY];
	private final int[] images = new int[CAPACITY];

	private long offered;
	private volatile long published;
	private long consumed;

	private int lastSemaphore = -1;
	private boolean lastAcquired;
	private int lastResult;
	private int lastImage = -1;

	/** Render thread: reserves the next result slot. False when {@link #CAPACITY} are outstanding. */
	public boolean offer(int semaphore) {
		if (offered - consumed >= CAPACITY) {
			return false;
		}
		semaphores[(int) (offered & MASK)] = semaphore;
		offered++;
		return true;
	}

	/** Worker: result of the oldest unpublished acquire. */
	public void publish(boolean wasAcquired, int result, int image) {
		long p = published;
		int slot = (int) (p & MASK);
		acquired[slot] = wasAcquired;
		results[slot] = result;
		images[slot] = image;
		published = p + 1;
	}

	/** Acquires queued and not yet polled, finished or not. */
	public int outstanding() {
		return (int) (offered - consumed);
	}

	public boolean pending() {
		return offered != consumed;
	}

	/** The oldest acquire has finished and can be polled without waiting. */
	public boolean ready() {
		return published != consumed;
	}

	/** Render thread: consumes the oldest finished acquire. False if none has finished. */
	public boolean poll() {
		if (published == consumed) {
			return false;
		}
		int slot = (int) (consumed & MASK);
		lastSemaphore = semaphores[slot];
		lastAcquired = acquired[slot];
		lastResult = results[slot];
		lastImage = images[slot];
		consumed++;
		return true;
	}

	public int lastSemaphore() { return lastSemaphore; }
	public boolean lastAcquired() { return lastAcquired; }
	public int lastResult() { return lastResult; }
	public int lastImage() { return lastImage; }

	/** True when the last polled acquire produced an image whose semaphore will be signaled. */
	public boolean lastSignaled(int success, int suboptimal) {
		return lastAcquired && (lastResult == success || lastResult == suboptimal);
	}

	/**
	 * Render thread, worker idle: hands every unconsumed successful acquire to {@code signaled}
	 * (those semaphores must be waited on before reuse) and empties the queue.
	 */
	public int drain(int success, int suboptimal, IntConsumer signaled) {
		return drain(success, suboptimal, signaled, null);
	}

	/**
	 * Render thread, worker idle: hands unconsumed successful acquires to {@code signaled} and
	 * unconsumed failed/skipped acquires to {@code unsignaled} (when non-null) so callers can
	 * release their semaphore slots back to the pool.
	 */
	public int drain(int success, int suboptimal, IntConsumer signaled, IntConsumer unsignaled) {
		if (published != offered) {
			throw new IllegalStateException("Acquire worker is still running");
		}
		int count = 0;
		while (poll()) {
			if (lastSignaled(success, suboptimal)) {
				signaled.accept(lastSemaphore);
				count++;
			} else if (unsignaled != null) {
				unsignaled.accept(lastSemaphore);
			}
		}
		return count;
	}

	/** Render thread, worker idle: forgets everything (device loss or a fresh swapchain). */
	public void reset() {
		offered = 0L;
		published = 0L;
		consumed = 0L;
		lastSemaphore = -1;
		lastAcquired = false;
		lastResult = 0;
		lastImage = -1;
	}
}
