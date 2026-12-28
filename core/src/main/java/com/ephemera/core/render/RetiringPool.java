package com.ephemera.core.render;

import java.util.ArrayList;
import java.util.function.Predicate;

/**
 * Pool of GPU-backed slots that are reused only after the GPU finished reading them.
 *
 * <p>A slot is {@linkplain #acquire acquired} for writing, then {@linkplain #retire retired} once the
 * last submit that reads it has been recorded; the caller attaches that submit's fence to the slot.
 * {@link Retirement#done} polls the fence without blocking, so up to {@link SubmitDepth#MAX}
 * submits in flight simply keep more slots busy instead of stalling the render thread. The pool
 * never hands out a busy slot; when none is free and the pool is full the caller falls back to the
 * CPU path for that frame. Render thread only.
 */
public final class RetiringPool<T> {
	public interface Retirement<T> {
		/** True once the GPU finished every submit that read {@code slot}. Must not block. */
		boolean done(T slot);

		/** Releases a slot the pool drops, for example one that is too small to reuse. */
		void destroy(T slot);
	}

	private final Retirement<T> retirement;
	private final int maxSlots;
	private final ArrayList<T> free = new ArrayList<>();
	private final ArrayList<T> retiring = new ArrayList<>();
	private int live;

	public RetiringPool(Retirement<T> retirement, int maxSlots) {
		this.retirement = retirement;
		this.maxSlots = maxSlots;
	}

	/**
	 * Returns a free slot that satisfies {@code fits}, or {@code null}. A free slot that does not fit
	 * is destroyed when the pool is full, so the caller can create a bigger one.
	 */
	public T acquire(Predicate<T> fits) {
		poll();
		for (int i = free.size() - 1; i >= 0; i--) {
			T slot = free.get(i);
			if (fits.test(slot)) {
				free.remove(i);
				return slot;
			}
		}
		if (live >= maxSlots && !free.isEmpty()) {
			T dropped = free.remove(free.size() - 1);
			live--;
			retirement.destroy(dropped);
		}
		return null;
	}

	/** True if a new slot may be created. Call after {@link #acquire} returned {@code null}. */
	public boolean canCreate() {
		return live < maxSlots;
	}

	/** Registers a newly created slot, which the caller now owns as acquired. */
	public void created() {
		live++;
	}

	/** Returns an acquired slot; it becomes free again once {@link Retirement#done} says so. */
	public void retire(T slot) {
		retiring.add(slot);
	}

	/** Moves every retired slot whose fence has signalled to the free list. */
	public void poll() {
		for (int i = retiring.size() - 1; i >= 0; i--) {
			T slot = retiring.get(i);
			if (retirement.done(slot)) {
				retiring.remove(i);
				free.add(slot);
			}
		}
	}

	/** Destroys every free slot. Slots the GPU may still read stay pooled until they retire. */
	public void trimFree() {
		poll();
		for (T slot : free) {
			retirement.destroy(slot);
			live--;
		}
		free.clear();
	}

	/**
	 * Transfers all returned slots to the backend destruction queue at device close.
	 * Only valid when destroy() itself defers freeing resources until GPU users retire.
	 */
	public void enqueueForDeviceClose() {
		for (T slot : retiring) retirement.destroy(slot);
		for (T slot : free) retirement.destroy(slot);
		live -= retiring.size() + free.size();
		retiring.clear();
		free.clear();
	}

	public int live() {
		return live;
	}

	public int busy() {
		return retiring.size();
	}

	public int freeCount() {
		return free.size();
	}
}
