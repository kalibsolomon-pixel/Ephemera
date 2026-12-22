package com.ephemera.core.render;

/**
 * How many submits the CPU may keep ahead of the GPU.
 *
 * <p>Vanilla waits for submit {@code next - 2} right after advancing to {@code next}. Uncapped
 * throughput frames may wait for {@code next - 3} instead, so one late frame (a tick, a WDDM
 * present stall) no longer blocks the render thread. Every ring indexed by submit (command pools,
 * destruction queue, checkpoints, GL fences and persistent mappings) is sized for
 * {@link #MAX}, so either depth can be chosen per submit: a slot for {@code next} was last used
 * by {@code next - MAX}, which every depth up to {@code MAX} has already retired.
 */
public final class SubmitDepth {
	/** Vanilla depth and the only one used under VSync, frame caps, Ultra and capture. */
	public static final int VANILLA = 2;
	/** Ring size for every submit-indexed resource, and the deepest wait. */
	public static final int MAX = 3;
	/** Opt-out ({@code -Dephemera.render.deepQueue=false}) that keeps every submit at vanilla depth. */
	public static final boolean ALLOWED = !"false".equals(System.getProperty("ephemera.render.deepQueue"));

	private SubmitDepth() {}

	/** Two pre-acquires require two images beyond the surface minimum. */
	public static boolean supportsDeepAcquire(boolean latestReady, int surfaceMinimum, int images) {
		return !latestReady && surfaceMinimum > 0 && images - surfaceMinimum >= 2;
	}

	/**
	 * Depth for the submit that just finished. {@code lowLatencyWaited} keeps a GPU-bound Reflex
	 * frame at vanilla depth, so the queue cannot grow while the pacer is trying to drain it.
	 */
	public static int select(boolean enabled, boolean uncappedThroughput, boolean lowLatencyWaited) {
		return ALLOWED && enabled && uncappedThroughput && !lowLatencyWaited ? MAX : VANILLA;
	}

	/**
	 * Submit to wait for after advancing to {@code next}. Never the current submit, and never
	 * older than its own ring slot's previous user.
	 */
	public static long retireIndex(long next, int depth) {
		return next - Math.max(1, Math.min(MAX, depth));
	}

	/**
	 * True once nothing recorded during submit {@code recorded} can still be read by the GPU,
	 * without asking the GPU: either the backend already observed it complete
	 * ({@code knownCompleted}, {@link Long#MIN_VALUE} when unknown), or the encoder has advanced
	 * more than {@link #MAX} submits past it, which every depth has waited for. A negative
	 * {@code recorded} (never stamped) is never retired by this test.
	 */
	public static boolean retired(long recorded, long current, long knownCompleted) {
		if (recorded < 0L) {
			return false;
		}
		return recorded <= knownCompleted || current - recorded > MAX;
	}
}
