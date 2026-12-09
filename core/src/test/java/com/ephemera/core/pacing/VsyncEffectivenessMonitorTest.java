package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class VsyncEffectivenessMonitorTest {
	@Test
	void fifoLatestReadyUncappedDefersToPresentAndNeverAutoCapsToRefresh() {
		// FIFO_LATEST_READY with Unlimited cap: yield to the presentation engine, even if the
		// fast-frame detector would report "bypassed" (present() never blocks in that mode).
		assertTrue(VsyncEffectivenessMonitor.defersToVsync(true, true, false, 0));
		assertTrue(VsyncEffectivenessMonitor.defersToVsync(true, true, true, 0));
		assertFalse(VsyncEffectivenessMonitor.capsToRefresh(true, true, false, 0));
		assertFalse(VsyncEffectivenessMonitor.capsToRefresh(true, true, true, 0));
	}

	@Test
	void fifoLatestReadyWithExplicitCapIsSoftwarePacedAtThatCap() {
		assertFalse(VsyncEffectivenessMonitor.defersToVsync(true, true, false, 120));
		assertFalse(VsyncEffectivenessMonitor.defersToVsync(true, true, false, 300));
		// The explicit cap stands as-is; never replaced by the refresh rate.
		assertFalse(VsyncEffectivenessMonitor.capsToRefresh(true, true, false, 120));
	}

	@Test
	void standardFifoKeepsBypassDetectionAndRefreshSafetyCap() {
		// Working FIFO VSync defers regardless of cap.
		assertTrue(VsyncEffectivenessMonitor.defersToVsync(true, false, false, 0));
		assertTrue(VsyncEffectivenessMonitor.defersToVsync(true, false, false, 120));
		// Bypassed FIFO VSync: software pacing, and an uncapped frame is capped to refresh.
		assertFalse(VsyncEffectivenessMonitor.defersToVsync(true, false, true, 0));
		assertTrue(VsyncEffectivenessMonitor.capsToRefresh(true, false, false, 0));
		assertFalse(VsyncEffectivenessMonitor.capsToRefresh(true, false, false, 144));
		// VSync off: never defers, never auto-caps.
		assertFalse(VsyncEffectivenessMonitor.defersToVsync(false, false, false, 0));
		assertFalse(VsyncEffectivenessMonitor.defersToVsync(false, true, false, 0));
		assertFalse(VsyncEffectivenessMonitor.capsToRefresh(false, false, false, 0));
	}

	@Test
	void workingHardwareVsyncNeverTrips() {
		VsyncEffectivenessMonitor monitor = new VsyncEffectivenessMonitor();
		long t = 1_000_000_000L;
		long period240 = 1_000_000_000L / 240; // ~4.167 ms

		// Initial 4-frame swapchain queue warmup burst (0.5 ms each) must NOT trip the detector
		for (int i = 0; i < 4; i++) {
			assertFalse(monitor.observeVsyncFrame(t, 240, false));
			t += 500_000L;
		}
		// Steady VSync frames at 240 Hz reset the streak
		for (int i = 0; i < 200; i++) {
			assertFalse(monitor.observeVsyncFrame(t, 240, false));
			t += period240;
		}
		assertFalse(monitor.isBypassed());
	}

	@Test
	void sustainedUncappedFramesWithVsyncOnTripsBypassAndSoftwarePacingPreservesState() {
		VsyncEffectivenessMonitor monitor = new VsyncEffectivenessMonitor();
		long t = 1_000_000_000L;

		// 1st frame seeds timestamp, then FAST_STREAK_TRIGGER fast frames (~0.6 ms = ~1666 fps on 240 Hz)
		assertFalse(monitor.observeVsyncFrame(t, 240, false));
		for (int i = 1; i < VsyncEffectivenessMonitor.FAST_STREAK_TRIGGER; i++) {
			t += 600_000L;
			assertFalse(monitor.observeVsyncFrame(t, 240, false), "Should not trip early at frame " + i);
		}
		t += 600_000L;
		assertTrue(monitor.observeVsyncFrame(t, 240, false), "Should trip after sustained uncapped frames");
		assertTrue(monitor.isBypassed());

		// Once software pacer takes over at 240 fps (softwarePaced = true), bypass stays latched
		for (int i = 0; i < 60; i++) {
			t += 4_166_667L;
			assertTrue(monitor.observeVsyncFrame(t, 240, true));
		}
	}

	@Test
	void resumingBlockingPresentsOrSurfaceReconfigureClearsBypass() {
		VsyncEffectivenessMonitor monitor = new VsyncEffectivenessMonitor();
		long t = 1_000_000_000L;
		for (int i = 0; i <= VsyncEffectivenessMonitor.FAST_STREAK_TRIGGER; i++) {
			monitor.observeVsyncFrame(t, 240, false);
			t += 500_000L;
		}
		assertTrue(monitor.isBypassed());

		// Non-blocking presents (~50 us) keep bypass active
		for (int i = 0; i < 20; i++) {
			monitor.observePresentBlockWhileBypassed(50_000L, 240);
		}
		assertTrue(monitor.isBypassed());

		// Sustained VBlank blocking (~3.2 ms on 240 Hz) hands control back to hardware VSync
		for (int i = 0; i < VsyncEffectivenessMonitor.RESYNC_STREAK_TRIGGER - 1; i++) {
			monitor.observePresentBlockWhileBypassed(3_200_000L, 240);
			assertTrue(monitor.isBypassed());
		}
		monitor.observePresentBlockWhileBypassed(3_200_000L, 240);
		assertFalse(monitor.isBypassed());

		// Re-trip and verify refresh rate change or reset() clears immediately
		for (int i = 0; i <= VsyncEffectivenessMonitor.FAST_STREAK_TRIGGER; i++) {
			monitor.observeVsyncFrame(t, 240, false);
			t += 500_000L;
		}
		assertTrue(monitor.isBypassed());
		assertFalse(monitor.observeVsyncFrame(t + 500_000L, 144, false));
		assertFalse(monitor.isBypassed());
	}
}
