package com.ephemera.render.terrain;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Change counters the chunk batcher uses to decide whether last frame's regional plan is
 * still exact. Every event that can change which section layers are drawable, where their
 * geometry lives, or which sections are visible bumps a counter; the batcher only reuses a
 * plan when no counter moved since it was built (plus camera, fog, culling and section-list
 * identity checks of its own).
 *
 * <ul>
 *   <li>{@link #topology()}: allocation mirrored or freed, mesh closed, section mesh
 *   swapped, dispatcher disposed. Bumped from whichever thread performs the change.</li>
 *   <li>{@link #visibleSections()}: {@code LevelRenderer.visibleSections} cleared (every
 *   frustum application clears it before refilling). Render thread only.</li>
 * </ul>
 */
public final class TerrainTopology {
	private static final AtomicLong TOPOLOGY = new AtomicLong();
	/** Bumped on custom index-buffer replacements (translucent re-sorts) that do not alter mesh-shader sections or translucent visibility membership. */
	private static final AtomicLong INDEX_REPLACE = new AtomicLong();
	private static final AtomicLong DIRTY_SECTIONS = new AtomicLong(1L);
	private static final AtomicLong BLOCK_ENTITY_MESHES = new AtomicLong(1L);
	private static final AtomicInteger BLOCK_ENTITY_PUBLISH_IN_FLIGHT = new AtomicInteger();
	private static volatile long visibleSections;
	private static volatile long expectedChunksEpoch;
	private static final AtomicLong LOADED_CHUNKS = new AtomicLong();

	public static long loadedChunksEpoch() { return LOADED_CHUNKS.get(); }
	public static void bumpLoadedChunks() { LOADED_CHUNKS.incrementAndGet(); }

	/** Frontier membership may change without a change in size or backing set. */
	public static long expectedChunksEpoch() {
		return expectedChunksEpoch;
	}

	static void bumpExpectedChunks() {
		expectedChunksEpoch++;
	}

	// Content digest of the freshly refilled visibleSections list, maintained incrementally by
	// SectionOcclusionGraphDigestMixin as applyFrustum's visitor appends and reset by
	// TerrainLevelRendererChunkBatchMixin at each clearVisibleSections. Lets the extractor's
	// clean-frame skip compare list CONTENT (which survives rotation-only frames) instead of the
	// per-refill epoch (which every rotation frame defeats). Two independent 64-bit rolled mixes
	// of the packed section node (never object identity: RotatingSectionStorage recycles
	// RenderSection instances in place), plus the size. Render-thread confined; consumers must
	// check via MixinHealth that both contributing mixins actually applied before trusting it.
	public static long visibleSectionsDigest1;
	public static long visibleSectionsDigest2;
	public static int visibleSectionsDigestSize;

	private TerrainTopology() {}

	public static long topology() {
		return TOPOLOGY.get();
	}

	public static void bumpTopology() {
		TOPOLOGY.incrementAndGet();
	}

	public static long indexReplace() {
		return INDEX_REPLACE.get();
	}

	public static void allocationChanged(boolean translucentIndex, int before, int after) {
		// Changes of readiness alter membership even when only an index allocation was touched.
		if (translucentIndex && before == after) bumpIndexReplace();
		else bumpTopology();
	}

	public static void bumpIndexReplace() {
		INDEX_REPLACE.incrementAndGet();
	}

	public static long visibleSections() {
		return visibleSections;
	}

	public static void bumpVisibleSections() {
		visibleSections++;
		visibleSectionsDigest1 = 0L;
		visibleSectionsDigest2 = 0L;
		visibleSectionsDigestSize = 0;
	}

	public static long dirtySections() {
		return DIRTY_SECTIONS.get();
	}

	public static void bumpDirtySections() {
		DIRTY_SECTIONS.incrementAndGet();
	}

	public static long blockEntityMeshes() {
		return BLOCK_ENTITY_MESHES.get();
	}

	/**
	 * The extractor caches sections, then reads each section's current mesh. Only a
	 * change in membership requires a live scan. Compare under the section lock
	 * before swapping the mesh and pass the result to endBlockEntityPublish.
	 */
	public static boolean beginBlockEntityPublish(boolean before, boolean after) {
		if (before == after) return false;
		BLOCK_ENTITY_PUBLISH_IN_FLIGHT.incrementAndGet();
		return true;
	}

	public static void endBlockEntityPublish(boolean tracked) {
		if (!tracked) return;
		// Readers check the in-flight count before the epoch. Publish the new
		// epoch first so observing zero also observes the membership change.
		BLOCK_ENTITY_MESHES.incrementAndGet();
		BLOCK_ENTITY_PUBLISH_IN_FLIGHT.decrementAndGet();
	}

	public static int blockEntityPublishInFlight() {
		return BLOCK_ENTITY_PUBLISH_IN_FLIGHT.get();
	}
}
