package com.ephemera.core.pacing;

import com.ephemera.core.config.EphemeraConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class CapturePacingPolicyTest {
	@Test
	void resolvesCaptureFpsCapRespectingUserCap() {
		assertEquals(0, CapturePacingPolicy.resolveCaptureFpsCap(EphemeraConfig.CaptureFpsCapMode.OFF, 240, 0));
		assertEquals(165, CapturePacingPolicy.resolveCaptureFpsCap(EphemeraConfig.CaptureFpsCapMode.OFF, 240, 165));

		assertEquals(240, CapturePacingPolicy.resolveCaptureFpsCap(EphemeraConfig.CaptureFpsCapMode.REFRESH_RATE, 240, 0));
		assertEquals(144, CapturePacingPolicy.resolveCaptureFpsCap(EphemeraConfig.CaptureFpsCapMode.REFRESH_RATE, 144, 0));
		assertEquals(60, CapturePacingPolicy.resolveCaptureFpsCap(EphemeraConfig.CaptureFpsCapMode.REFRESH_RATE, 0, 0));

		// Never raises a stricter user cap
		assertEquals(120, CapturePacingPolicy.resolveCaptureFpsCap(EphemeraConfig.CaptureFpsCapMode.REFRESH_RATE, 240, 120));
		assertEquals(120, CapturePacingPolicy.resolveCaptureFpsCap(EphemeraConfig.CaptureFpsCapMode.FPS_180, 240, 120));
		assertEquals(60, CapturePacingPolicy.resolveCaptureFpsCap(EphemeraConfig.CaptureFpsCapMode.FPS_60, 240, 120));
		assertEquals(180, CapturePacingPolicy.resolveCaptureFpsCap(EphemeraConfig.CaptureFpsCapMode.FPS_180, 240, 0));
	}

	@Test
	void reducesSpinTailDuringCapture() {
		assertEquals(500, CapturePacingPolicy.effectiveSpinTailMicros(500, false, true));
		assertEquals(300, CapturePacingPolicy.effectiveSpinTailMicros(500, true, true));
		assertEquals(450, CapturePacingPolicy.effectiveSpinTailMicros(500, true, false));
		assertEquals(100, CapturePacingPolicy.effectiveSpinTailMicros(100, true, true));
	}

	@Test
	void tightensUploadBudgetDuringCaptureWithFloorAndCeiling() {
		assertEquals(4_000_000L, CapturePacingPolicy.effectiveUploadBudgetNs(4_000_000L, false));
		assertEquals(1_500_000L, CapturePacingPolicy.effectiveUploadBudgetNs(4_000_000L, true));
		assertEquals(650_000L, CapturePacingPolicy.effectiveUploadBudgetNs(1_000_000L, true));
		assertEquals(500_000L, CapturePacingPolicy.effectiveUploadBudgetNs(600_000L, true));
	}

	@Test
	void expandsSwapchainImagesForEveryUncappedPresentMode() {
		// Uncapped borderless -> 6 images (minImg + 4 for 3-deep submit + 3-deep pre-acquire)
		assertEquals(6, CapturePacingPolicy.preferredVulkanSwapchainImages(2, 8, 3, true, true, false));
		// Uncapped windowed/exclusive (FSE-disallowed) -> 6 images
		assertEquals(6, CapturePacingPolicy.preferredVulkanSwapchainImages(2, 8, 3, true, false, false));
		// Uncapped capture in windowed/exclusive -> stays at 4 images
		assertEquals(4, CapturePacingPolicy.preferredVulkanSwapchainImages(2, 8, 3, true, false, true));
		// VSync (FIFO) -> stays at 3 images to avoid latency
		assertEquals(3, CapturePacingPolicy.preferredVulkanSwapchainImages(2, 8, 3, false, true, true));
		// Respects surface maxImageCount clamp
		assertEquals(3, CapturePacingPolicy.preferredVulkanSwapchainImages(2, 3, 3, true, true, true));
		assertEquals(5, CapturePacingPolicy.preferredVulkanSwapchainImages(2, 5, 3, true, true, false));
		// Unlimited maxImageCount (0 per Vulkan spec) -> 6 images
		assertEquals(6, CapturePacingPolicy.preferredVulkanSwapchainImages(2, 0, 3, true, true, false));
	}

	@Test
	void uncappedSwapchainLeavesRoomForDeepPreAcquire() {
		// A surface minimum of 3 asks for minImg + 4 = 7 images (5 under capture).
		assertEquals(7, CapturePacingPolicy.preferredVulkanSwapchainImages(3, 8, 3, true, true, false));
		assertEquals(7, CapturePacingPolicy.preferredVulkanSwapchainImages(3, 0, 3, true, false, false));
		assertEquals(5, CapturePacingPolicy.preferredVulkanSwapchainImages(3, 8, 3, true, true, true));
		assertEquals(8, CapturePacingPolicy.preferredVulkanSwapchainImages(4, 0, 3, true, false, false));
		// Still clamped by maxImageCount, and never below the surface minimum.
		assertEquals(4, CapturePacingPolicy.preferredVulkanSwapchainImages(3, 4, 3, true, true, false));
		assertEquals(3, CapturePacingPolicy.preferredVulkanSwapchainImages(3, 3, 3, true, true, false));
		// FIFO keeps the vanilla request.
		assertEquals(3, CapturePacingPolicy.preferredVulkanSwapchainImages(3, 8, 3, false, true, false));
		// A minimum of 2 asks for 6 images when uncapped and not capturing.
		assertEquals(6, CapturePacingPolicy.preferredVulkanSwapchainImages(2, 8, 3, true, true, false));
	}
}
