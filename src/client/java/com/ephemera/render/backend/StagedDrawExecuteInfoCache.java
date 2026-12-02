package com.ephemera.render.backend;

import net.minecraft.client.renderer.StagedVertexBuffer;

/**
 * Mixin duck interface implemented by {@code StagedVertexBuffer$Draw} so
 * {@code StagedVertexBuffer.getExecuteInfo} can reuse its immutable
 * {@link StagedVertexBuffer.ExecuteInfo} record across retained GUI frames without per-draw
 * allocation.
 */
public interface StagedDrawExecuteInfoCache {
	StagedVertexBuffer.ExecuteInfo ephemera$cachedExecuteInfo();

	void ephemera$setCachedExecuteInfo(StagedVertexBuffer.ExecuteInfo info);

	int ephemera$indexCount();

	boolean ephemera$hasQuadSorting();
}
