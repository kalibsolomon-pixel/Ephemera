package com.ephemera.render.backend;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.render.backend.VulkanModernCapabilities.PresentMode;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.KHRPresentModeFifoLatestReady;
import org.lwjgl.vulkan.KHRSurface;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VulkanPresentModeTest {
	@Test
	void latestReadyIsOptInOnlyForImmediateWithoutMailbox() {
		var defaults = new EphemeraConfig();
		assertTrue(defaults.backendVulkanMailboxUncapped);
		assertFalse(defaults.backendVulkanTearFreeUncapped);
		assertTrue(VulkanModernCapabilities.useLatestReady(PresentMode.FIFO, true, true, false, true));
		assertFalse(VulkanModernCapabilities.useLatestReady(PresentMode.FIFO, false, false, true, false));
		assertFalse(VulkanModernCapabilities.useLatestReady(PresentMode.IMMEDIATE, false, true, false, false));
		assertTrue(VulkanModernCapabilities.useLatestReady(PresentMode.IMMEDIATE, false, true, true, false));
		assertFalse(VulkanModernCapabilities.useLatestReady(PresentMode.IMMEDIATE, true, true, true, false));
		assertFalse(VulkanModernCapabilities.useLatestReady(PresentMode.IMMEDIATE, false, true, true, true));
		assertFalse(VulkanModernCapabilities.useLatestReady(PresentMode.MAILBOX, true, true, true, false));
	}

	@Test
	void mailboxChangesOnlyRebuildSurfacesWithTwoUsableChoicesAndVsyncOff() {
		assertFalse(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.FIFO, true, true));
		assertFalse(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.FIFO_RELAXED, true, true));
		assertFalse(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.IMMEDIATE, true, false));
		assertFalse(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.MAILBOX, false, true));
		assertTrue(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.IMMEDIATE, true, true));
		assertTrue(VulkanModernCapabilities.mailboxChoiceApplies(PresentMode.MAILBOX, true, true));
	}

	@Test
	void reportsTheCreatedModeAndReleasesTheLatestReadyFlagOnReconfiguration() {
		PresentMode original = VulkanModernCapabilities.presentMode();
		boolean switchable = VulkanModernCapabilities.canSwitchMailbox();
		boolean fallback = VulkanModernCapabilities.canSwitchTearFree();
		try {
			var latest = PresentMode.fromVulkan(KHRPresentModeFifoLatestReady.VK_PRESENT_MODE_FIFO_LATEST_READY_KHR);
			VulkanModernCapabilities.setPresentMode(latest, false, true);
			assertFalse(VulkanModernCapabilities.canSwitchMailbox());
			assertTrue(VulkanModernCapabilities.canSwitchTearFree());
			assertEquals(PresentMode.FIFO_LATEST_READY, VulkanModernCapabilities.presentMode());
			assertTrue(VulkanModernCapabilities.isFifoLatestReadyActive());

			VulkanModernCapabilities.setPresentMode(PresentMode.fromVulkan(KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR));
			assertFalse(VulkanModernCapabilities.canSwitchMailbox());
			assertEquals(PresentMode.IMMEDIATE, VulkanModernCapabilities.presentMode());
			assertFalse(VulkanModernCapabilities.canSwitchTearFree());
			assertFalse(VulkanModernCapabilities.isFifoLatestReadyActive());
			assertEquals(PresentMode.FIFO, PresentMode.fromVulkan(KHRSurface.VK_PRESENT_MODE_FIFO_KHR));
			assertEquals(PresentMode.MAILBOX, PresentMode.fromVulkan(KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR));
			assertEquals(PresentMode.FIFO_RELAXED, PresentMode.fromVulkan(KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR));
			assertEquals(PresentMode.UNKNOWN, PresentMode.fromVulkan(-1));
		} finally {
			VulkanModernCapabilities.setPresentMode(original, switchable, fallback);
		}
	}
}
