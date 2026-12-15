package com.ephemera.render.backend;

import net.minecraft.client.renderer.StagedVertexBuffer;

/**
 * Mixin duck interface implemented by {@code StagedVertexBuffer$Draw} so
 * {@code StagedVertexBuffer} can pool {@code Draw} instances across frames and cache up to 4
 * immutable {@link StagedVertexBuffer.ExecuteInfo} records (covering rotating multi-buffered GPU
 * vertex/index buffers without per-draw heap allocation).
 */
public interface StagedDrawExecuteInfoCache {
	int EXEC_RING_SIZE = 4;

	/**
	 * Looks up a cached {@link StagedVertexBuffer.ExecuteInfo} matching every field exactly,
	 * or returns {@code null} on miss. Caller must verify GPU buffers are still open.
	 */
	StagedVertexBuffer.ExecuteInfo ephemera$findExecuteInfo(
		Object vertexBuffer,
		Object indexBuffer,
		Object indexType,
		int baseVertex,
		int firstIndex,
		int indexCount,
		Object topology
	);

	void ephemera$storeExecuteInfo(StagedVertexBuffer.ExecuteInfo info, Object indexBuffer, Object topology);

	void ephemera$clearExecuteInfoCache();

	/** Resets vertex/index counts and re-arms the pooled slice list for a new frame's draw. */
	void ephemera$prepareForReuse(Object quadSorting);

	/** Releases per-frame sorting/slice references while keeping the ExecuteInfo ring warm. */
	void ephemera$resetForPool();

	int ephemera$indexCount();

	boolean ephemera$hasQuadSorting();
}
