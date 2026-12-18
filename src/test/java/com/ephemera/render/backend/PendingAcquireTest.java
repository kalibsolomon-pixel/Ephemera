package com.ephemera.render.backend;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK12.*;

final class PendingAcquireTest {
	@Test
	void resizeConsumesOnlySignalledSemaphoresAndOnlyOnce() {
		var slot = new PendingAcquire();
		assertFalse(slot.pending());
		for (int result : new int[]{VK_SUCCESS, VK_SUBOPTIMAL_KHR, VK_TIMEOUT, VK_ERROR_OUT_OF_DATE_KHR}) {
			slot.reserve(42L);
			assertThrows(IllegalStateException.class, () -> slot.reserve(43L));
			assertEquals(result == VK_SUCCESS || result == VK_SUBOPTIMAL_KHR ? 42L : 0L, slot.finish(true, result));
			assertFalse(slot.pending());
			assertEquals(0L, slot.finish(true, result));
		}
	}

	@Test
	void failedPresentNeverSignalsAndCannotReplaceAnEarlierSuccess() {
		var slot = new PendingAcquire();
		slot.reserve(11L);
		assertThrows(IllegalStateException.class, () -> slot.reserve(12L));
		assertEquals(11L, slot.finish(true, VK_SUCCESS));
		slot.reserve(12L);
		assertEquals(0L, slot.finish(false, VK_SUCCESS));
		assertFalse(slot.pending());
	}
}
