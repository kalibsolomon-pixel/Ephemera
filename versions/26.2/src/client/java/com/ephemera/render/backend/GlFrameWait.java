package com.ephemera.render.backend;

import com.ephemera.core.render.SubmitDepth;
import java.util.function.LongSupplier;

import static org.lwjgl.opengl.GL32C.GL_SYNC_FLUSH_COMMANDS_BIT;
import static org.lwjgl.opengl.GL32C.GL_TIMEOUT_EXPIRED;

/**
 * Render-thread wait helper for the oldest in-flight frame's mandatory completion fence.
 *
 * <p>On Windows AMD OpenGL drivers, repeated zero-timeout {@code glClientWaitSync(0)} spin-polling
 * stalls command submission and inflates {@code SwapBuffers} duration (~26% throughput loss).
 * Instead, issue one zero-timeout poll with {@code GL_SYNC_FLUSH_COMMANDS_BIT} (fast path when the
 * fence has already retired) and fall straight through to a single blocking driver wait.
 */
public final class GlFrameWait {
	private final WaitSync sync;
	private final LongSupplier clock;
	private long probeBeforeBlockNs;
	private long lastSwap, windowNs, firstStall, backoffStart;
	private long exitWindowNs;
	private int exitFrames;
	private int backoffs, earlyFrames;
	private int windowFrames;
	private boolean fast;

	@FunctionalInterface
	public interface WaitSync {
		int waitSync(long fence, int flags, long timeoutNs);
	}

	public GlFrameWait(WaitSync sync, LongSupplier clock) {
		this.sync = sync;
		this.clock = clock;
	}

	public static boolean monitorSwaps(boolean gameplay, boolean dxgi, int renderDistance, String override) {
		return gameplay && !dxgi && renderDistance >= 32 && override == null;
	}

	/** Native Windows AMD at long view distances can block for several milliseconds inside
	 * SwapBuffers. Only revert to the original wait order after repeated stalls at high FPS.
	 * A slower GPU-bound camera pan benefits from keeping swap and retirement overlapped. */
	public void observeSwap(long now, long swapNs) {
		if (lastSwap == 0L || now - lastSwap >= 100_000_000L) {
			resetSwaps();
			lastSwap = now;
			return;
		}
		// A pair of 20 ms hitches must not by itself turn a 0.45 ms baseline into a
		// GPU-bound window. Only the cadence estimate is capped, never the stall measurement.
		long interval = Math.min(2_000_000L, now - lastSwap);
		windowNs += interval;
		lastSwap = now;
		if (backoffStart != 0L) {
			earlyFrames++;
			// A turn can make the scene GPU-bound well before the 256-frame estimate
			// catches up. Clip isolated swap stalls and require a fresh baseline on exit.
			exitWindowNs += interval;
			if (++exitFrames == 32) {
				if (exitWindowNs > 32L * 750_000L) {
					resetSwaps();
					lastSwap = now;
					return;
				}
				exitFrames = 0;
				exitWindowNs = 0L;
			}
		}
		if (++windowFrames == 256) {
			// Enter below 0.5 ms/frame and leave above 0.6 ms/frame to avoid oscillation.
			fast = windowNs <= 256L * (fast ? 600_000L : 500_000L);
			windowNs = 0L;
			windowFrames = 0;
			if (!fast) firstStall = backoffStart = 0L;
		}
		if (!fast) return;
		if (backoffStart != 0L) {
			if (now - backoffStart >= 8_000_000_000L) backoffStart = 0L;
		} else if (swapNs >= 8_000_000L) {
			if (firstStall != 0L && now - firstStall <= 2_000_000_000L) {
				backoffStart = now;
				exitFrames = 0;
				exitWindowNs = 0L;
				backoffs++;
				firstStall = 0L;
			} else {
				firstStall = now;
			}
		}
	}

	public boolean waitBeforeSwap() {
		return backoffStart != 0L;
	}

	public int backoffs() { return backoffs; }
	public int earlyFrames() { return earlyFrames; }

	public void resetSwaps() {
		exitFrames = 0;
		exitWindowNs = 0L;
		lastSwap = windowNs = firstStall = backoffStart = 0L;
		windowFrames = 0;
		fast = false;
	}

	/** The submit's mandatory wait: two frames back, or three when GlSubmitDepthMixin queues deeper. */
	public static boolean eligible(long current, long index, long timeoutNs, boolean uncapped) {
		return uncapped && (timeoutNs == Long.MAX_VALUE || timeoutNs == -1L)
			&& index <= current - SubmitDepth.VANILLA && index >= current - SubmitDepth.MAX;
	}

	/**
	 * DXGI has already polled its ordered blit fences. Avoid another flush request when
	 * the submit has completed in the meantime. On expiry the blocking call must flush
	 * since the presenter can still be batching commands. Never spin or shorten the wait.
	 */
	public int awaitDxgi(long fence, long diagnosticStart) {
		probeBeforeBlockNs = 0L;
		int status = sync.waitSync(fence, 0, 0L);
		if (status != GL_TIMEOUT_EXPIRED) return status;
		if (diagnosticStart != 0L) probeBeforeBlockNs = Math.max(1L, clock.getAsLong() - diagnosticStart);
		return sync.waitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, Long.MAX_VALUE);
	}

	public long probeBeforeBlockNs() {
		return probeBeforeBlockNs;
	}

	public int await(long fence) {
		return await(fence, Long.MAX_VALUE);
	}

	/** RenderPearl uses GL_TIMEOUT_IGNORED (-1), Blaze3D Long.MAX_VALUE. */
	public int await(long fence, long timeoutNs) {
		if (timeoutNs != Long.MAX_VALUE && timeoutNs != -1L) {
			return sync.waitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, timeoutNs);
		}
		int status = sync.waitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, 0L);
		if (status != GL_TIMEOUT_EXPIRED) {
			return status;
		}
		return sync.waitSync(fence, 0, timeoutNs);
	}
}
