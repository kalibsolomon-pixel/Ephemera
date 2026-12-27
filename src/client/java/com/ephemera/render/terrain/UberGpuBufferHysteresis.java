package com.ephemera.render.terrain;

import com.ephemera.EphemeraCommon;
import com.mojang.blaze3d.vertex.TlsfAllocator;
import java.util.IdentityHashMap;
import java.util.function.BooleanSupplier;

/**
 * Render-thread hysteresis tracker for {@code UberGpuBuffer} heap closures.
 *
 * <p>Keep the last cutout and eligible translucent heaps across short gaps in flight.
 * No speculative allocations. Other layers and excess heaps keep the short timeout.
 */
public final class UberGpuBufferHysteresis {
	public static final long HEAP_RETENTION_NS = 2_000_000_000L;
	static final long CUTOUT_RETENTION_NS = 12_000_000_000L;

	static final long TRANSLUCENT_RETENTION_NS = 45_000_000_000L;

	private record IdleHeap(long since, long deadline, boolean lastTranslucent) {}

	private static final IdentityHashMap<TlsfAllocator, IdleHeap> deadlines = new IdentityHashMap<>();
	private static long nextExpiryNs;

	private UberGpuBufferHysteresis() {}

	/** UberGpuBuffer prefixes the layer label when constructing its internal name. */
	static boolean isLastCutout(String bufferName, int heapCount) {
		return heapCount == 1 && "UberBuffer cutout".equals(bufferName);
	}

	public static boolean shouldCloseHeap(TlsfAllocator allocator, boolean completelyFree, String name, int heapCount) {
		if (!completelyFree || !EphemeraCommon.config().framePacerAdaptiveUploadBudget) {
			forget(allocator);
			return completelyFree;
		}
		return expired(allocator, name, heapCount, System.nanoTime(), TranslucentHeapBudget::available);
	}

	static boolean expired(TlsfAllocator allocator, String name, int heapCount, long now, BooleanSupplier room) {
		IdleHeap idle = deadlines.get(allocator);
		long since = idle == null ? now : idle.since();
		boolean lastTranslucent = heapCount == 1 && "UberBuffer translucent".equals(name);
		long due;
		if (lastTranslucent) {
			// Query the driver only on entry into the single-idle-heap state. Never
			// reserve new memory or stretch the deadline on subsequent upload passes.
			due = idle != null && idle.lastTranslucent() ? idle.deadline()
				: since + (room.getAsBoolean() ? TRANSLUCENT_RETENTION_NS : HEAP_RETENTION_NS);
		} else {
			due = since + (isLastCutout(name, heapCount) ? CUTOUT_RETENTION_NS : HEAP_RETENTION_NS);
		}
		if (now - due >= 0L) {
			forget(allocator);
			return true;
		}
		// Vanilla closes at most one heap per pass. The survivor may now be the
		// last heap. Preserve its original idle start when changing its deadline.
		if (idle == null || idle.deadline() != due || idle.lastTranslucent() != lastTranslucent) {
			if (idle != null) forget(allocator);
			if (deadlines.isEmpty() || due - nextExpiryNs < 0L) nextExpiryNs = due;
			deadlines.put(allocator, new IdleHeap(since, due, lastTranslucent));
		}
		return false;
	}

	private static void forget(TlsfAllocator allocator) {
		IdleHeap removed = deadlines.remove(allocator);
		if (removed == null || removed.deadline() != nextExpiryNs || deadlines.isEmpty()) return;
		// Recompute only on removal of the earliest deadline, never on quiet frames.
		boolean first = true;
		for (IdleHeap idle : deadlines.values()) {
			long due = idle.deadline();
			if (first || due - nextExpiryNs < 0L) nextExpiryNs = due;
			first = false;
		}
	}

	public static boolean hasExpiredFreeHeaps(long nowNs) {
		return !deadlines.isEmpty() && nowNs - nextExpiryNs >= 0L;
	}

	/** Drops all retained allocator references on dispatcher disposal / world unload. */
	public static void clear() {
		deadlines.clear();
	}
}
