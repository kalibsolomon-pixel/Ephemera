package com.ephemera.render.backend;

/**
 * Duck bridge mixed into {@code GlCommandEncoder} so {@link GlSharedFence} can poll or wait on a
 * submit index without allocating a new {@code GlFence} wrapper per buffer pool every frame.
 */
public interface GlEncoderBridge {
	boolean ephemera$awaitSubmit(long submitIndex, long timeoutNs);

	/**
	 * Arms swap-before-wait for the upcoming final {@code submit()} of {@code Minecraft.renderFrame}:
	 * the mandatory completion fence wait and {@code transientMemory.rotate()} are deferred together
	 * until {@link #ephemera$drainDeferredRetirement()} runs immediately after {@code glfwSwapBuffers}.
	 */
	default void ephemera$armDeferredRetirement() {}

	/** Finishes any deferred mandatory fence wait and {@code transientMemory.rotate()}. */
	default void ephemera$drainDeferredRetirement() {}

	/** Flushes deferred clears, FBO unbinds, and pass caches before an external present blit. */
	default void ephemera$flushBeforeExternalPresent() {}

	/** Optional zero-overhead GlDiag hook: records {@code GpuSurface.present()} duration when {@code -Dephemera.diag.gl=true}. */
	default void ephemera$recordDiagSwap(long swapNs) {}
}
