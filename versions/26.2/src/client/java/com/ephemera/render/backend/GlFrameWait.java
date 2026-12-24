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

	@FunctionalInterface
	public interface WaitSync {
		int waitSync(long fence, int flags, long timeoutNs);
	}

	public GlFrameWait(WaitSync sync, LongSupplier clock) {
		this.sync = sync;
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
			return status;
		}
		return sync.waitSync(fence, 0, timeoutNs);
	}
}
