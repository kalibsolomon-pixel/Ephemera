package com.ephemera.render.backend;

import com.ephemera.core.render.SubmitDepth;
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

	/** The submit's mandatory wait: two frames back, or three when GlSubmitDepthMixin queues deeper. */
	public static boolean eligible(long current, long index, long timeoutNs, boolean uncapped) {
		return uncapped && (timeoutNs == Long.MAX_VALUE || timeoutNs == -1L)
			&& index <= current - SubmitDepth.VANILLA && index >= current - SubmitDepth.MAX;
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
			backoff = 0;
			return status;
		}
		if (backoff > 0) {
			backoff--;
			return sync.waitSync(fence, 0, timeoutNs);
		}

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
		return sync.waitSync(fence, 0, timeoutNs);
	}
}
