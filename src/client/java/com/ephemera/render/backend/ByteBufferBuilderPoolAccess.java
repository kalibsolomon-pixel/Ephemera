package com.ephemera.render.backend;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;

/**
 * Per-builder render-thread pool for {@code ByteBufferBuilder$Result} instances owned strictly
 * inside {@code StagedVertexBuffer} (never exposed to external callers).
 */
public interface ByteBufferBuilderPoolAccess {
	ByteBufferBuilder.Result ephemera$buildStagedResult();

	void ephemera$recycleStagedResult(ByteBufferBuilder.Result result);
}
