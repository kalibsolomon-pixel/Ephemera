package com.ephemera.render.instancing;

import org.lwjgl.system.MemoryUtil;

/** Growable off-heap staging for instance records. Reused across frames; render thread only. */
public final class InstanceStaging {
	private long address;
	private long capacity;
	private long used;

	/** Reserves {@code bytes} and returns their address; earlier addresses may move on growth. */
	public long reserve(long bytes) {
		long need = used + bytes;
		if (need > capacity) {
			long grown = Math.max(Math.max(4096L, capacity * 2L), need);
			long moved = address == 0L ? MemoryUtil.nmemAlloc(grown) : MemoryUtil.nmemRealloc(address, grown);
			if (moved == 0L) {
				throw new OutOfMemoryError("Ephemera instance staging");
			}
			address = moved;
			capacity = grown;
		}
		long at = address + used;
		used = need;
		return at;
	}

	/** Gives back the last {@code bytes}, for a capture that failed half-way. */
	public void unreserve(long bytes) {
		used = Math.max(0L, used - bytes);
	}

	public long address() {
		return address;
	}

	public long used() {
		return used;
	}

	public void reset() {
		used = 0L;
	}

	/** Releases the memory when it grew far beyond what recent frames used. */
	public void trim(long keep) {
		if (address != 0L && capacity > Math.max(keep, 4096L) * 4L && used == 0L) {
			MemoryUtil.nmemFree(address);
			address = 0L;
			capacity = 0L;
		}
	}

	/** Frees the off-heap buffer immediately (world unload / teardown). */
	public void free() {
		if (address != 0L) {
			MemoryUtil.nmemFree(address);
			address = 0L;
			capacity = 0L;
		}
		used = 0L;
	}
}
