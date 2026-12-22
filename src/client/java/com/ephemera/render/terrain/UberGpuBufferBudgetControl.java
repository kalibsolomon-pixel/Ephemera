package com.ephemera.render.terrain;

/**
 * Per-frame upload pacing seam for {@code UberGpuBuffer}, allowing
 * {@code SectionRenderDispatcher.uploadTerrainBuffersToGpu()} to defer overflow staged meshes
 * atomically across matching {@code vertexBuffer}/{@code indexBuffer} pairs without freeing
 * previously drawable allocations early.
 */
public interface UberGpuBufferBudgetControl {
	int ephemera$stagedCount();

	boolean ephemera$hasSkippedStaged();

	void ephemera$collectStaged(TerrainUploadQueue queue, int layerBit);

	void ephemera$deferUnselected(TerrainUploadQueue queue);

	void ephemera$restoreDeferred();
}
