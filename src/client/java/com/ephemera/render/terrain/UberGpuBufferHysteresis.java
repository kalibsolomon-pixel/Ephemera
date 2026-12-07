package com.ephemera.render.terrain;

import com.ephemera.EphemeraCommon;
import com.mojang.blaze3d.vertex.TlsfAllocator;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Render-thread hysteresis tracker for {@code UberGpuBuffer} heap closures.
 *
 * <p>Retains newly emptied multi-megabyte GPU heaps for a short cooldown ({@value #HEAP_RETENTION_NS}
 * ns) so flight churn doesn't thrash driver allocations, while removing expired allocators once
 * closed and letting {@code SectionRenderDispatcher.uploadTerrainBuffersToGpu} know when an
 * expired heap is waiting to be reclaimed even during quiet frames with zero staged uploads.
 */
public final class UberGpuBufferHysteresis {
	public static final long HEAP_RETENTION_NS = 2_000_000_000L;

	private static final IdentityHashMap<TlsfAllocator, Long> FREE_SINCE_NS = new IdentityHashMap<>();

	private UberGpuBufferHysteresis() {}

	/** Decides whether vanilla may close a heap whose {@code isCompletelyFree()} returned {@code completelyFree}. */
	public static boolean shouldCloseHeap(TlsfAllocator allocator, boolean completelyFree) {
		if (!EphemeraCommon.config().framePacerAdaptiveUploadBudget) {
			FREE_SINCE_NS.remove(allocator);
			return completelyFree;
		}
		if (!completelyFree) {
			FREE_SINCE_NS.remove(allocator);
			return false;
		}
		long now = System.nanoTime();
		Long freeSince = FREE_SINCE_NS.get(allocator);
		if (freeSince == null) {
			FREE_SINCE_NS.put(allocator, now);
			return false;
		}
		if (now - freeSince >= HEAP_RETENTION_NS) {
			FREE_SINCE_NS.remove(allocator);
			return true;
		}
		return false;
	}

	/** True when at least one retained empty heap has exceeded its retention cooldown and awaits closure. */
	public static boolean hasExpiredFreeHeaps(long nowNs) {
		if (FREE_SINCE_NS.isEmpty()) {
			return false;
		}
		for (Map.Entry<TlsfAllocator, Long> e : FREE_SINCE_NS.entrySet()) {
			if (nowNs - e.getValue() >= HEAP_RETENTION_NS) {
				return true;
			}
		}
		return false;
	}

	/** Drops all retained allocator references on dispatcher disposal / world unload. */
	public static void clear() {
		FREE_SINCE_NS.clear();
	}
}
