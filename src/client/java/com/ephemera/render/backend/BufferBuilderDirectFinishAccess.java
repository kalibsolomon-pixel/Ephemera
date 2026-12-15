package com.ephemera.render.backend;

/** Finishes a {@code BufferBuilder} straight into a {@code StagedVertexBuffer$Draw} without {@code MeshData}. */
public interface BufferBuilderDirectFinishAccess {
	void ephemera$finishIntoStagedDraw(StagedDrawDirectAppend draw);
}
