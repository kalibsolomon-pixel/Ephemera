package com.ephemera.render.backend;

import static org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR;
import static org.lwjgl.vulkan.VK12.VK_SUCCESS;

/** Render-thread ownership of the one acquire queued immediately after a present. */
public final class PendingAcquire {
	private long semaphore;

	public boolean pending() {
		return semaphore != 0L;
	}

	public void reserve(long handle) {
		if (handle == 0L || pending()) throw new IllegalStateException("Invalid or overlapping swapchain acquire");
		semaphore = handle;
	}

	/** Transfer the wait to the blit or, on cancellation, the swapchain drain. */
	public long finish(boolean acquired, int result) {
		long handle = semaphore;
		semaphore = 0L;
		return acquired && (result == VK_SUCCESS || result == VK_SUBOPTIMAL_KHR) ? handle : 0L;
	}
}
