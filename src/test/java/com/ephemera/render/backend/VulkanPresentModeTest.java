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
	void mailboxChangesOnlyRebuildSurfacesWithTwoUsableChoicesAndVsyncOff() {
		assertFalse(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.FIFO, true, true, true));
		assertFalse(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.FIFO_RELAXED, true, true, true));
		assertFalse(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.IMMEDIATE, true, false, false));
		assertFalse(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.MAILBOX, false, true, true));
		assertTrue(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.IMMEDIATE, true, false, true));
		assertTrue(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.IMMEDIATE, true, true, false));
		assertTrue(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.MAILBOX, true, true, false));
	}

	@Test
	void reportsTheCreatedModeAndReleasesTheLatestReadyFlagOnReconfiguration() {
		PresentMode original = VulkanModernCapabilities.presentMode();
		boolean switchable = VulkanModernCapabilities.canSwitchMailbox();
		try {
			var latest = PresentMode.fromVulkan(KHRPresentModeFifoLatestReady.VK_PRESENT_MODE_FIFO_LATEST_READY_KHR);
			VulkanModernCapabilities.setPresentMode(latest, true);
			assertTrue(VulkanModernCapabilities.canSwitchMailbox());
			assertEquals(PresentMode.FIFO_LATEST_READY, VulkanModernCapabilities.presentMode());
			assertTrue(VulkanModernCapabilities.isFifoLatestReadyActive());

			VulkanModernCapabilities.setPresentMode(PresentMode.fromVulkan(KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR));
			assertFalse(VulkanModernCapabilities.canSwitchMailbox());
			assertEquals(PresentMode.IMMEDIATE, VulkanModernCapabilities.presentMode());
			assertFalse(VulkanModernCapabilities.isFifoLatestReadyActive());
			assertEquals(PresentMode.FIFO, PresentMode.fromVulkan(KHRSurface.VK_PRESENT_MODE_FIFO_KHR));
			assertEquals(PresentMode.MAILBOX, PresentMode.fromVulkan(KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR));
			assertEquals(PresentMode.FIFO_RELAXED, PresentMode.fromVulkan(KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR));
			assertEquals(PresentMode.UNKNOWN, PresentMode.fromVulkan(-1));
		} finally {
			VulkanModernCapabilities.setPresentMode(original, switchable);
		}
	}
}
