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
	/** Default uncapped throughput depth for Vulkan and WGL OpenGL. */
	public static final int DEEP = 3;
	/** Ring size for every submit-indexed resource, and the deepest wait (OpenGL DXGI async present). */
	public static final int MAX = 4;
	/** Opt-out ({@code -Dephemera.render.deepQueue=false}) that keeps every submit at vanilla depth. */
	public static final boolean ALLOWED = !"false".equals(System.getProperty("ephemera.render.deepQueue"));
	private static final boolean GL_DXGI_DEPTH_4 = Integer.getInteger("ephemera.gl.dxgiSubmitDepth", 4) >= 4;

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
		return ALLOWED && enabled && uncappedThroughput && !lowLatencyWaited ? DEEP : VANILLA;
	}

	/**
	 * Depth for OpenGL submits: uses {@link #MAX} (4) only when asynchronous DXGI presentation owns
	 * the uncapped frame (absorbing OpenGL driver-thread command translation without blocking the
	 * render thread), and {@link #DEEP} (3) on stock WGL uncapped frames.
	 */
	public static int select(boolean enabled, boolean uncappedThroughput, boolean lowLatencyWaited, boolean glDxgiAsync) {
		if (!ALLOWED || !enabled || !uncappedThroughput || lowLatencyWaited) {
			return VANILLA;
		}
		return glDxgiAsync && GL_DXGI_DEPTH_4 ? MAX : DEEP;
	}

	/** Ramps submit depth upward by at most one per submit so waited indices stay monotonically non-decreasing. */
	public static int ramp(int previousDepth, int targetDepth) {
		int clampedPrev = Math.max(VANILLA, Math.min(MAX, previousDepth));
		int clampedTarget = Math.max(VANILLA, Math.min(MAX, targetDepth));
		return clampedTarget > clampedPrev ? Math.min(clampedTarget, clampedPrev + 1) : clampedTarget;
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
