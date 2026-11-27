package com.ephemera.render.backend;

import com.ephemera.render.pacing.EphemeraPacerRuntime;

/**
 * Coordinates idle block eviction across all {@code TransientBlockAllocator} pools on the render
 * thread so at most one warm GPU staging block is freed per frame globally, preventing multi-pool
 * synchronized eviction spikes on {@code 1% Low} / {@code p99} frame times.
 */
public final class TransientEvictionPacer {
	private static final long FALLBACK_INTERVAL_NS = 16_000_000L;

	private static long lastEvictFrameSeq = Long.MIN_VALUE;
	private static long lastEvictFallbackNs;
	private static boolean hasFallbackEvict;

	private TransientEvictionPacer() {}

	/**
	 * Attempts to claim the single global idle-block eviction slot for the current render frame.
	 * Render-thread only. Falls back to a 16 ms wall-clock interval if frame pacing is disabled
	 * and {@code frameSequence()} remains zero.
	 */
	public static boolean tryClaimFrameEviction() {
		long seq = EphemeraPacerRuntime.budget().frameSequence();
		if (seq != 0L) {
			if (seq == lastEvictFrameSeq) {
				return false;
			}
			lastEvictFrameSeq = seq;
			return true;
		}
		long now = System.nanoTime();
		if (hasFallbackEvict && now - lastEvictFallbackNs < FALLBACK_INTERVAL_NS) {
			return false;
		}
		lastEvictFallbackNs = now;
		hasFallbackEvict = true;
		return true;
	}
}
