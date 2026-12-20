package com.ephemera.render.backend;

import java.util.function.LongSupplier;

import static org.lwjgl.opengl.GL32C.GL_SYNC_FLUSH_COMMANDS_BIT;
import static org.lwjgl.opengl.GL32C.GL_TIMEOUT_EXPIRED;

/** Render-thread state for the previous frame's mandatory completion wait. */
public final class GlFrameWait {
	private static final long PROBE_NS = 64_000L;
	private static final int BACKOFF_FRAMES = 16;
	private final WaitSync sync;
	private final LongSupplier clock;
	private int backoff;

	@FunctionalInterface
	public interface WaitSync {
		int waitSync(long fence, int flags, long timeoutNs);
	}

	public GlFrameWait(WaitSync sync, LongSupplier clock) {
		this.sync = sync;
		this.clock = clock;
	}

	public static boolean eligible(long current, long index, long timeoutNs, boolean uncapped) {
		return uncapped && timeoutNs == Long.MAX_VALUE && index == current - 2;
	}

	public int await(long fence) {
		if (backoff > 0) {
			backoff--;
			return sync.waitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, Long.MAX_VALUE);
		}
		int status = sync.waitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, 0L);
		if (status != GL_TIMEOUT_EXPIRED) return status;

		// A short wait can finish before the driver would wake the render thread.
		// The first poll already flushed this context. Never advance on timeout.
		long start = clock.getAsLong();
		do {
			for (int i = 0; i < 16; i++) Thread.onSpinWait();
			status = sync.waitSync(fence, 0, 0L);
			if (status != GL_TIMEOUT_EXPIRED) return status;
		} while (clock.getAsLong() - start < PROBE_NS);

		// Avoid paying the probe budget every frame in GPU-bound scenes.
		backoff = BACKOFF_FRAMES;
		return sync.waitSync(fence, 0, Long.MAX_VALUE);
	}
}
