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
	void onlyAFullFastWindowCanShortenNativeWarmup() {
		var timing = new VulkanTimelinePacing();
		long now = 0L;
		assertFalse(timing.warmedUp(now));
		for (int i = 0; i < 128; i++) assertFalse(timing.warmedUp(now += 1_360_000L));
		for (int i = 0; i < 127; i++) assertFalse(timing.warmedUp(now += 1_250_000L));
		assertTrue(timing.warmedUp(now += 1_250_000L));
		timing.reset();
		assertTrue(timing.warmedUp(now + 1_800_000L));
	}

	@Test
	void largeSurfaceWaitsForHeadroomAndDropsSpareSlotBeforeSlowPans() {
		var timing = new VulkanTimelinePacing();
		long now = 0L;
		for (int i = 0; i < 128; i++) timing.observeFrame(now += 1_300_000L, true);
		assertFalse(timing.useSpareSlot());
		for (int i = 0; i < 128; i++) timing.observeFrame(now += 1_250_000L, true);
		assertTrue(timing.useSpareSlot());
		for (int i = 0; i < 128; i++) timing.observeFrame(now += 1_330_000L, true);
		assertTrue(timing.useSpareSlot());
		for (int i = 0; i < 128; i++) timing.observeFrame(now += 1_420_000L, true);
		assertFalse(timing.useSpareSlot());
	}

	@Test
	void nativeWarmupSurvivesPacingAndSwapchainResets() {
		var timing = new VulkanTimelinePacing();
		assertFalse(timing.warmedUp(0L));
		timing.reset();
		assertFalse(timing.warmedUp(14_999_999_999L));
		assertTrue(timing.warmedUp(15_000_000_000L));
		timing.reset();
		assertTrue(timing.warmedUp(15_000_000_001L));
	}

	@Test
	void skipPollingAtVeryShortIntervalsOrAfterAStall() {
		var timing = new VulkanTimelinePacing();
		long now = 10_000_000L;
		for (int i = 0; i < 80; i++) timing.observeFrame(now += 320_000L, false);
		assertTrue(timing.useSpareSlot());
		assertFalse(timing.pollFastSlot());
		for (int i = 0; i < 80; i++) timing.observeFrame(now += 600_000L, false);
		assertTrue(timing.pollFastSlot());
		timing.observeFrame(now + 4_000_000L, false);
		assertFalse(timing.pollFastSlot());
	}

	@Test
	void linearMipsRequireTheMeasuredNvidiaDevice() {
		String gpu = "NVIDIA GeForce RTX 4060 Laptop GPU";
		assertTrue(VulkanModernCapabilities.useLinearTerrainMips(VulkanModernCapabilities.VENDOR_NVIDIA, gpu));
		assertFalse(VulkanModernCapabilities.useLinearTerrainMips(VulkanModernCapabilities.VENDOR_AMD, gpu));
		assertFalse(VulkanModernCapabilities.useLinearTerrainMips(VulkanModernCapabilities.VENDOR_INTEL, gpu));
		assertFalse(VulkanModernCapabilities.useLinearTerrainMips(VulkanModernCapabilities.VENDOR_NVIDIA, null));
		assertFalse(VulkanModernCapabilities.useLinearTerrainMips(VulkanModernCapabilities.VENDOR_NVIDIA, "NVIDIA GeForce RTX 4060"));
	}

	@Test
	void largeSurfaceDropsSpareSlotWhenGpuSlowsDownAndShortensDelayOnLateFrames() {
		var timing = new VulkanTimelinePacing();
		long now = 10_000_000L;
		for (int i = 0; i < 80; i++) {
			now += 1_120_000L;
			timing.observeFrame(now, true);
			timing.observeCompletion(now - 800_000L, now);
		}
		assertTrue(timing.useSpareSlot());
		long onTime = timing.observeCompletion(now + 320_000L, now + 1_120_000L);
		assertTrue(onTime > 500_000L && onTime < 600_000L);
		long late = timing.observeCompletion(now + 2_200_000L, now + 3_000_000L);
		assertTrue(late < onTime);
		for (int i = 0; i < 64; i++) timing.observeFrame(now += 1_500_000L, true);
		assertFalse(timing.useSpareSlot());
	}

	@Test
	void spareSlotRequiresSustainedFastFramesAndResetsOnStalls() {
		var timing = new VulkanTimelinePacing();
		long now = 10_000_000L;
		timing.observeFrame(now, false);
		timing.observeFrame(now += 400_000L, false);
		assertFalse(timing.useSpareSlot());
		for (int i = 0; i < 64; i++) timing.observeFrame(now += 500_000L, false);
		assertTrue(timing.useSpareSlot());
		for (int i = 0; i < 64; i++) timing.observeFrame(now += 860_000L, false);
		assertTrue(timing.useSpareSlot());
		for (int i = 0; i < 64; i++) timing.observeFrame(now += 1_200_000L, false);
		assertFalse(timing.useSpareSlot());
		for (int i = 0; i < 64; i++) timing.observeFrame(now += 860_000L, false);
		assertFalse(timing.useSpareSlot());
		for (int i = 0; i < 64; i++) timing.observeFrame(now += 500_000L, false);
		assertTrue(timing.useSpareSlot());
		timing.observeFrame(now += 4_000_000L, false);
		assertFalse(timing.useSpareSlot());
		for (int i = 0; i < 64; i++) timing.observeFrame(now += 500_000L, false);
		assertTrue(timing.useSpareSlot());
		timing.reset();
		assertFalse(timing.useSpareSlot());
		timing.observeFrame(now + 400_000L, false);
		assertFalse(timing.useSpareSlot());
	}

	@Test
	void timelineDelayRequiresRecentGpuWorkAndCannotExceedTheActualWait() {
		var timing = new VulkanTimelinePacing();
		long now = 10_000_000L;
		assertEquals(0L, timing.observeCompletion(now - 600_000L, now));
		for (int i = 0; i < 80; i++) {
			now += 1_800_000L;
			assertEquals(0L, timing.observeCompletion(now - 100_000L, now));
		}
		assertTrue(timing.shouldPoll(now));
		now += 1_800_000L;
		assertEquals(700_000L, timing.observeCompletion(now - 900_000L, now));
		now += 1_800_000L;
		assertEquals(200_000L, timing.observeCompletion(now - 200_000L, now));
		assertFalse(timing.shouldPoll(now + 4_000_000L));
		now += 5_000_000L;
		assertEquals(0L, timing.observeCompletion(now - 600_000L, now));
		assertFalse(timing.shouldPoll(now));
		timing.reset();
		assertEquals(0L, timing.observeCompletion(now, now + 1_800_000L));
	}

	@Test
	void abnormalWaitCutoffIsolates2500UsThresholdWithoutResettingWarmup() {
		assertEquals(25_000_000L, VulkanTimelinePacing.PRE_INPUT_WAIT_BUDGET_NS);
		var timing = new VulkanTimelinePacing();
		long now = 10_000_000L;
		assertFalse(timing.warmedUp(now));
		for (int i = 0; i < 128; i++) timing.warmedUp(now += 1_200_000L);
		assertTrue(timing.warmedUp(now));
		for (int i = 0; i < 80; i++) {
			now += 1_500_000L;
			timing.observeFrame(now, true);
			timing.observeCompletion(now - 600_000L, now);
		}
		assertTrue(timing.shouldPoll(now));

		// Boundary: wait == 2,500,000 ns at a sub-4 ms completion interval (2.7 ms) retains cadence.
		now += 2_700_000L;
		assertTrue(timing.observeCompletion(now - 2_500_000L, now) > 0L);
		assertTrue(timing.shouldPoll(now));

		// Boundary + 1 ns: wait == 2,500,001 ns at the same sub-4 ms interval (2.7 ms) invalidates cadence.
		now += 2_700_000L;
		assertEquals(0L, timing.observeCompletion(now - 2_500_001L, now));
		assertFalse(timing.shouldPoll(now));
		assertTrue(timing.warmedUp(now));

		// Re-anchor on normal frame, then warm up and verify 2.6 ms wait at 3.0 ms interval also invalidates.
		now += 1_500_000L;
		assertEquals(0L, timing.observeCompletion(now - 600_000L, now));
		long resumed = 0L;
		for (int i = 0; i < 32; i++) {
			now += 1_500_000L;
			resumed = timing.observeCompletion(now - 600_000L, now);
		}
		assertTrue(resumed > 0L);
		assertTrue(timing.shouldPoll(now));
		now += 3_000_000L;
		assertEquals(0L, timing.observeCompletion(now - 2_600_000L, now));
		assertFalse(timing.shouldPoll(now));

		// Explicit invalidation (e.g. on 25 ms timeout) clears cadence without resetting warmup;
		// a >= 4 ms frame gap on the next observeFrame clears spareSlot as documented.
		for (int i = 0; i < 80; i++) {
			now += 1_100_000L;
			timing.observeFrame(now, true);
			timing.observeCompletion(now - 600_000L, now);
		}
		assertTrue(timing.useSpareSlot());
		timing.invalidateCompletion();
		assertFalse(timing.shouldPoll(now));
		assertTrue(timing.warmedUp(now));
		timing.observeFrame(now + 12_000_000L, true);
		assertFalse(timing.useSpareSlot());
	}

	@Test
	void laptopTimelinePacingRespectsDeviceAndDriverOverride() {
		assertTrue(VulkanNativeLowLatency.withinTimelineBudget(1080, 720));
		assertTrue(VulkanNativeLowLatency.withinTimelineBudget(1280, 720));
		assertTrue(VulkanNativeLowLatency.withinTimelineBudget(2560, 1440));
		assertFalse(VulkanNativeLowLatency.withinTimelineBudget(3840, 2160));
		assertFalse(VulkanNativeLowLatency.withinTimelineBudget(0, 720));
		String laptop = "NVIDIA GeForce RTX 4060 Laptop GPU";
		int nv = VulkanModernCapabilities.VENDOR_NVIDIA;
		assertTrue(VulkanNativeLowLatency.preferTimelinePacing(true, nv, laptop, null));
		assertFalse(VulkanNativeLowLatency.preferTimelinePacing(false, nv, laptop, null));
		assertFalse(VulkanNativeLowLatency.preferTimelinePacing(true, VulkanModernCapabilities.VENDOR_AMD, laptop, null));
		assertFalse(VulkanNativeLowLatency.preferTimelinePacing(true, VulkanModernCapabilities.VENDOR_INTEL, laptop, null));
		assertFalse(VulkanNativeLowLatency.preferTimelinePacing(true, nv, "NVIDIA GeForce RTX 4060", null));
		assertFalse(VulkanNativeLowLatency.preferTimelinePacing(true, nv, "NVIDIA GeForce RTX 4070 Laptop GPU", null));
		assertFalse(VulkanNativeLowLatency.preferTimelinePacing(true, nv, null, null));
		assertFalse(VulkanNativeLowLatency.preferTimelinePacing(true, nv, laptop, "true"));
		assertFalse(VulkanNativeLowLatency.preferTimelinePacing(true, nv, laptop, "false"));
	}

	@Test
	void laptopTimelinePacingOnlyOwnsUncappedImmediateReflexFrames() {
		var reflex = EphemeraConfig.VulkanLowLatencyMode.REFLEX;
		assertFalse(VulkanNativeLowLatency.useTimelinePacing(false, true, reflex, PresentMode.IMMEDIATE));
		assertFalse(VulkanNativeLowLatency.useTimelinePacing(true, false, reflex, PresentMode.IMMEDIATE));
		for (var mode : EphemeraConfig.VulkanLowLatencyMode.values()) {
			for (var present : PresentMode.values()) {
				assertEquals(mode == reflex && present == PresentMode.IMMEDIATE,
					VulkanNativeLowLatency.useTimelinePacing(true, true, mode, present));
			}
		}
	}

	@Test
	void reflexHandoffRequiresFreshGameplayOrAnOwnedTransientFrame() {
		var mode = EphemeraConfig.VulkanLowLatencyMode.REFLEX;
		var immediate = PresentMode.IMMEDIATE;
		assertTrue(VulkanNativeLowLatency.canYieldToDxgi(true, mode, immediate, false, true, false, false));
		assertTrue(VulkanNativeLowLatency.canYieldToDxgi(true, mode, immediate, false, false, true, true));
		assertFalse(VulkanNativeLowLatency.canYieldToDxgi(true, mode, immediate, false, false, false, true));
		assertFalse(VulkanNativeLowLatency.canYieldToDxgi(true, mode, immediate, false, false, true, false));
		assertFalse(VulkanNativeLowLatency.canYieldToDxgi(true, mode, immediate, true, true, true, false));
		assertFalse(VulkanNativeLowLatency.canYieldToDxgi(false, mode, immediate, false, true, false, false));
		for (var other : EphemeraConfig.VulkanLowLatencyMode.values()) {
			for (var present : PresentMode.values()) {
				assertEquals(other == mode && present == immediate,
					VulkanNativeLowLatency.canYieldToDxgi(true, other, present, false, true, true, false));
			}
		}
	}

	@Test
	void mailboxMonitorIsSpecificToEligibleWindowsNvidiaLaptops() {
		String laptop = "NVIDIA GeForce RTX 4060 Laptop GPU";
		int nv = VulkanModernCapabilities.VENDOR_NVIDIA;
		assertTrue(VulkanMailboxMonitor.supported(true, nv, laptop, false, false, true));
		assertFalse(VulkanMailboxMonitor.supported(false, nv, laptop, false, false, true));
		assertFalse(VulkanMailboxMonitor.supported(true, VulkanModernCapabilities.VENDOR_AMD, laptop, false, false, true));
		assertFalse(VulkanMailboxMonitor.supported(true, VulkanModernCapabilities.VENDOR_INTEL, laptop, false, false, true));
		assertFalse(VulkanMailboxMonitor.supported(true, nv, "NVIDIA GeForce RTX 4060", false, false, true));
		assertFalse(VulkanMailboxMonitor.supported(true, nv, laptop, true, false, true));
		assertFalse(VulkanMailboxMonitor.supported(true, nv, laptop, false, true, true));
		assertFalse(VulkanMailboxMonitor.supported(true, nv, laptop, false, false, false));
	}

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
