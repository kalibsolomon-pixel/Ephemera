package com.ephemera.core.render;

import java.util.Arrays;

/**
 * Bookkeeping for staging memory split into equal slabs that are recycled independently.
 *
 * <p>A ring of three large buffers can only rotate once every write in the oldest one is done,
 * so one long-lived reservation pins all of it. Here each slab has its own write offset, count of
 * open reservations and the newest submit that read it. A slab is reused once it has no open
 * reservations and that submit has completed, so a pinned slab never blocks the others.
 *
 * <p>Offsets are global: {@code slab * slabBytes + offsetInSlab}. Creating and destroying the
 * memory behind a slab is the caller's job; {@link #slabCount()} only grows by one at a time,
 * and {@link #trimIdle} only removes slabs from the top. Not thread-safe.
 */
public final class StagingSlabs {
	public static final long INVALID = -1L;

	private final long slabBytes;
	private final int minSlabs;
	private final int maxSlabs;
	private final long[] used;
	private final int[] live;
	private final long[] lastSubmit;
	private final boolean[] usedSinceTrim;
	private int count;
	private int current;
	private int growthLimit;

	public StagingSlabs(long slabBytes, int minSlabs, int maxSlabs) {
		if (slabBytes <= 0 || minSlabs < 1 || maxSlabs < minSlabs) {
			throw new IllegalArgumentException("slabBytes=" + slabBytes + " min=" + minSlabs + " max=" + maxSlabs);
		}
		this.slabBytes = slabBytes;
		this.minSlabs = minSlabs;
		this.maxSlabs = maxSlabs;
		used = new long[maxSlabs];
		live = new int[maxSlabs];
		lastSubmit = new long[maxSlabs];
		usedSinceTrim = new boolean[maxSlabs];
		Arrays.fill(lastSubmit, Long.MIN_VALUE);
		count = minSlabs;
		growthLimit = maxSlabs;
	}

	public long slabBytes() {
		return slabBytes;
	}

	public int slabCount() {
		return count;
	}

	public int maxSlabs() {
		return maxSlabs;
	}

	/** Caps growth at {@code slabs}, e.g. while memory for further slabs does not exist yet. */
	public void setGrowthLimit(int slabs) {
		growthLimit = Math.max(minSlabs, Math.min(maxSlabs, slabs));
	}

	public static int slabOf(long globalOffset, long slabBytes) {
		return (int) (globalOffset / slabBytes);
	}

	public int slabOf(long globalOffset) {
		return slabOf(globalOffset, slabBytes);
	}

	public long localOffset(long globalOffset) {
		return globalOffset % slabBytes;
	}

	/**
	 * Reserves {@code bytes} for writes that submit {@code submit} will read. {@code tracked}
	 * reservations stay open until {@link #release}; untracked ones only wait for the submit.
	 *
	 * @param completed newest completed submit
	 * @return the global offset, or {@link #INVALID} if the request is larger than a slab or every
	 *         slab is still in use and none can be added
	 */
	public long allocate(long bytes, long alignment, long submit, long completed, boolean tracked) {
		if (bytes <= 0 || bytes > slabBytes || alignment <= 0 || (alignment & (alignment - 1)) != 0) {
			return INVALID;
		}
		int slab = current;
		long start = (used[slab] + alignment - 1) & -alignment;
		if (start + bytes > slabBytes) {
			slab = nextFree(completed);
			if (slab < 0) {
				return INVALID;
			}
			current = slab;
			used[slab] = 0;
			start = 0;
		}
		used[slab] = start + bytes;
		if (tracked) {
			live[slab]++;
		}
		lastSubmit[slab] = Math.max(lastSubmit[slab], submit);
		usedSinceTrim[slab] = true;
		return (long) slab * slabBytes + start;
	}

	/** Moves the newest reader of the slab holding {@code globalOffset} forward, e.g. when a copy is recorded late. */
	public void touch(long globalOffset, long submit) {
		int slab = slabOf(globalOffset);
		if (slab >= 0 && slab < count) {
			lastSubmit[slab] = Math.max(lastSubmit[slab], submit);
			usedSinceTrim[slab] = true;
		}
	}

	/** Closes a tracked reservation. */
	public void release(long globalOffset) {
		int slab = slabOf(globalOffset);
		if (slab >= 0 && slab < count && live[slab] > 0) {
			live[slab]--;
		}
	}

	public int liveReservations(int slab) {
		return live[slab];
	}

	public boolean reusable(int slab, long completed) {
		return live[slab] == 0 && lastSubmit[slab] <= completed;
	}

	private int nextFree(long completed) {
		for (int i = 1; i <= count; i++) {
			int slab = (current + i) % count;
			if (slab != current && reusable(slab, completed)) {
				return slab;
			}
		}
		if (count < growthLimit) {
			return count++;
		}
		// Only the current slab is left; reuse it once its own readers are done.
		return reusable(current, completed) ? current : -1;
	}

	/**
	 * Drops slabs above the minimum, highest first, that nothing used since the previous call
	 * and that are free. Call it at an idle interval. Returns the new slab count; the caller
	 * frees the memory of every slab at or above it.
	 */
	public int trimIdle(long completed) {
		while (count > minSlabs) {
			int top = count - 1;
			if (top == current || usedSinceTrim[top] || !reusable(top, completed)) {
				break;
			}
			used[top] = 0;
			lastSubmit[top] = Long.MIN_VALUE;
			count--;
		}
		Arrays.fill(usedSinceTrim, false);
		return count;
	}

	/** Forgets every reservation, e.g. after the caller waited for the device to go idle. */
	public void reset() {
		Arrays.fill(used, 0);
		Arrays.fill(live, 0);
		Arrays.fill(lastSubmit, Long.MIN_VALUE);
		Arrays.fill(usedSinceTrim, false);
		current = 0;
	}
}
