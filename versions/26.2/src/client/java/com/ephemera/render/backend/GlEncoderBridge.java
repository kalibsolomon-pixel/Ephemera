package com.ephemera.render.backend;

/**
 * Duck bridge mixed into {@code GlCommandEncoder} so {@link GlSharedFence} can poll or wait on a
 * submit index without allocating a new {@code GlFence} wrapper per buffer pool every frame.
 */
public interface GlEncoderBridge {
	boolean ephemera$awaitSubmit(long submitIndex, long timeoutNs);
}
