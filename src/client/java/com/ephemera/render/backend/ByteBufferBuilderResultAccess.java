package com.ephemera.render.backend;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;

/**
 * Validates {@code ByteBufferBuilder$Result} generation parity with {@code byteBuffer()},
 * exposes its byte length and native address without constructing a transient
 * {@code DirectByteBuffer} view, and supports safe per-builder pooling strictly for slices
 * owned internally by {@code StagedVertexBuffer}.
 */
public interface ByteBufferBuilderResultAccess {
	int ephemera$validatedSize();

	long ephemera$validatedAddress();

	ByteBufferBuilder ephemera$owner();

	boolean ephemera$isStagedOwned();

	void ephemera$markStagedOwned();

	void ephemera$reinit(long offset, int size, int generation);
}
