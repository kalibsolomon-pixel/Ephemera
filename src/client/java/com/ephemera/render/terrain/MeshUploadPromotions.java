package com.ephemera.render.terrain;

/** Tracks resident mesh uploads the cached indexed draw plan has not incorporated yet. */
final class MeshUploadPromotions {
	private static final int DISTANT_PROMOTE_BATCH = 32;
	// Allow a natural plan replacement over roughly two 240 Hz refresh periods.
	// The terrain remains visible via indexed draws throughout this interval.
	private static final long MAX_WAIT_MS = 8;
	private int pending;
	private long firstUploadMs;
	private boolean ready;

	void record(int uploaded, boolean promotedNear, long nowMs) {
		if (uploaded <= 0) return;
		if (pending == 0) firstUploadMs = nowMs;
		pending += uploaded;
		ready |= promotedNear || pending >= DISTANT_PROMOTE_BATCH;
	}

	// Checked even on frames without a drain. The last queued cache may have closed.
	boolean due(long nowMs) {
		return ready || (pending != 0 && nowMs - firstUploadMs >= MAX_WAIT_MS);
	}

	void reset() {
		pending = 0;
		ready = false;
	}
}
