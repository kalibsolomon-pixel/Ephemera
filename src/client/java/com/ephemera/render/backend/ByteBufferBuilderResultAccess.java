package com.ephemera.render.backend;

/**
 * Validates {@code ByteBufferBuilder$Result} generation parity with {@code byteBuffer()} and
 * exposes its byte length and native address without constructing a transient
 * {@code DirectByteBuffer} view.
 */
public interface ByteBufferBuilderResultAccess {
	int ephemera$validatedSize();

	long ephemera$validatedAddress();
}
