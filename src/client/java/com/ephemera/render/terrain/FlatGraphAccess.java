package com.ephemera.render.terrain;

import org.jspecify.annotations.Nullable;

/** Optional render-thread view. A negative epoch means the vanilla graph is in use. */
public interface FlatGraphAccess {
	@Nullable FlatSectionGraph ephemera$flatGraph();

	default long ephemera$expectedChunksEpoch() {
		return ephemera$flatGraph() == null ? -1L : TerrainTopology.expectedChunksEpoch();
	}
}
