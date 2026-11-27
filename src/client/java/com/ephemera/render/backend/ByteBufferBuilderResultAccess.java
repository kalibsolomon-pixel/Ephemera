package com.ephemera.render.backend;

/**
 * Validates {@code ByteBufferBuilder$Result} generation parity with {@code byteBuffer()} and
 * returns its byte length without constructing a transient {@code DirectByteBuffer} view.
 */
public interface ByteBufferBuilderResultAccess {
	int ephemera$validatedSize();
}
