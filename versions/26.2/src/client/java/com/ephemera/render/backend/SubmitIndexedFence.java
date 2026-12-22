package com.ephemera.render.backend;

/**
 * A shared per-submit fence that exposes its submit index, so pooled GPU resources can be stamped
 * with the submit that reads them and retired by comparing indices instead of polling the GPU.
 */
public interface SubmitIndexedFence {
	/** Submit the commands recorded when this fence was created belong to. */
	long ephemera$submitIndex();

	/** Newest submit the backend already knows completed, without a GPU query; {@link Long#MIN_VALUE} if unknown. */
	default long ephemera$knownCompletedSubmit() {
		return Long.MIN_VALUE;
	}
}
