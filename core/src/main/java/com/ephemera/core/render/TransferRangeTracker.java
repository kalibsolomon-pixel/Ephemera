package com.ephemera.core.render;

/**
 * Byte ranges touched by transfer commands recorded since the last transfer barrier, so the
 * Vulkan encoder can coalesce uploads into one barrier and flush only on a real hazard.
 *
 * <p>Writes to disjoint ranges of the same resource never conflict. A new access conflicts when it
 * overlaps a pending write (RAW / WAW), or when a new write overlaps a pending transfer read (WAR).
 * Unknown destinations ({@link #markUntracked()}), a zero handle, or a full table conflict with
 * everything until the caller flushes and calls {@link #clear()}. Fixed flat arrays, no allocation.
 */
public final class TransferRangeTracker {
	public static final int DEFAULT_CAPACITY = 64;
	/** Length meaning "whole resource" (textures, unknown extents). */
	public static final long WHOLE = Long.MAX_VALUE;

	private final long[] handles;
	private final long[] starts;
	private final long[] ends;
	private final boolean[] writes;
	// Hints only. Entries can collide or survive clear(), so validate against the live table.
	private final int[] readHints = new int[16];
	private int count;
	private boolean untracked;

	public TransferRangeTracker() {
		this(DEFAULT_CAPACITY);
	}

	public TransferRangeTracker(int capacity) {
		if (capacity <= 0) {
			throw new IllegalArgumentException("capacity must be positive");
		}
		handles = new long[capacity];
		starts = new long[capacity];
		ends = new long[capacity];
		writes = new boolean[capacity];
	}

	/** True when any transfer work since the last {@link #clear()} still needs a barrier. */
	public boolean pending() {
		return count != 0 || untracked;
	}

	public int size() {
		return count;
	}

	public int capacity() {
		return handles.length;
	}

	/**
	 * Whether pending transfers must be made visible before recording this access. A {@code true}
	 * result also covers a full table, so {@link #recordWrite}/{@link #recordRead} after a flush
	 * always has room.
	 */
	public boolean conflicts(long handle, long offset, long length, boolean write) {
		if (!pending()) {
			return false;
		}
		if (untracked || handle == 0L || count >= handles.length) {
			return true;
		}
		long start = offset;
		long end = end(offset, length);
		for (int i = 0; i < count; i++) {
			if (handles[i] == handle && (write || writes[i]) && start < ends[i] && starts[i] < end) {
				return true;
			}
		}
		return false;
	}

	public void recordWrite(long handle, long offset, long length) {
		record(handle, offset, length, true);
	}

	/**
	 * Records a transfer read so a later overlapping write in the same barrier window waits for it.
	 * Reads only matter while a write is pending, which every transfer copy guarantees.
	 */
	public void recordRead(long handle, long offset, long length) {
		record(handle, offset, length, false);
	}

	/** A transfer whose destination is unknown: every later access conflicts until {@link #clear()}. */
	public void markUntracked() {
		untracked = true;
	}

	public void clear() {
		count = 0;
		untracked = false;
	}

	private void record(long handle, long offset, long length, boolean write) {
		if (untracked) return;
		if (handle == 0L || count >= handles.length) {
			untracked = true;
			return;
		}
		long start = offset;
		long end = end(offset, length);
		// Rebinding a uniform or vertex buffer often repeats a read already covered by
		// this barrier window. Merge only touching reads after validating the live slot.
		int hint = 0;
		if (!write) {
			hint = (int) ((handle * 0x9E3779B97F4A7C15L) >>> 60);
			int i = readHints[hint];
			if (i < count && handles[i] == handle && !writes[i] && start <= ends[i] && starts[i] <= end) {
				starts[i] = Math.min(start, starts[i]);
				ends[i] = Math.max(end, ends[i]);
				return;
			}
		}
		// Merge into an existing entry for the same resource and access kind when the ranges touch:
		// consecutive heap uploads collapse into one entry and the table rarely fills.
		for (int i = 0; i < count; i++) {
			if (handles[i] == handle && writes[i] == write && start <= ends[i] && starts[i] <= end) {
				if (!write) readHints[hint] = i;
				if (start < starts[i]) {
					starts[i] = start;
				}
				if (end > ends[i]) {
					ends[i] = end;
				}
				return;
			}
		}
		handles[count] = handle;
		starts[count] = start;
		ends[count] = end;
		writes[count] = write;
		if (!write) readHints[hint] = count;
		count++;
	}

	private static long end(long offset, long length) {
		if (length <= 0L) {
			// Zero/negative-length accesses are treated as touching one byte: never silently skip a hazard.
			return offset + 1L;
		}
		long end = offset + length;
		return end < offset ? Long.MAX_VALUE : end;
	}
}
