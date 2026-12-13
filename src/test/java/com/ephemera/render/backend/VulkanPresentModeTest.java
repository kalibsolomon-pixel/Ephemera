package com.ephemera.render.backend;

import com.ephemera.render.backend.VulkanModernCapabilities.PresentMode;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.KHRPresentModeFifoLatestReady;
import org.lwjgl.vulkan.KHRSurface;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VulkanPresentModeTest {
	@Test
	void reportsTheCreatedModeAndReleasesTheLatestReadyFlagOnReconfiguration() {
		PresentMode original = VulkanModernCapabilities.presentMode();
		try {
			var latest = PresentMode.fromVulkan(KHRPresentModeFifoLatestReady.VK_PRESENT_MODE_FIFO_LATEST_READY_KHR);
			VulkanModernCapabilities.setPresentMode(latest);
			assertEquals(PresentMode.FIFO_LATEST_READY, VulkanModernCapabilities.presentMode());
			assertTrue(VulkanModernCapabilities.isFifoLatestReadyActive());

			VulkanModernCapabilities.setPresentMode(PresentMode.fromVulkan(KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR));
			assertEquals(PresentMode.IMMEDIATE, VulkanModernCapabilities.presentMode());
			assertFalse(VulkanModernCapabilities.isFifoLatestReadyActive());
			assertEquals(PresentMode.FIFO, PresentMode.fromVulkan(KHRSurface.VK_PRESENT_MODE_FIFO_KHR));
			assertEquals(PresentMode.MAILBOX, PresentMode.fromVulkan(KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR));
			assertEquals(PresentMode.FIFO_RELAXED, PresentMode.fromVulkan(KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR));
			assertEquals(PresentMode.UNKNOWN, PresentMode.fromVulkan(-1));
		} finally {
			VulkanModernCapabilities.setPresentMode(original);
		}
	}
}
