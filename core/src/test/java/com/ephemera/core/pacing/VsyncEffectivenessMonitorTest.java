package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class VsyncEffectivenessMonitorTest {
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

	@Test
	void periodicReprobeAllowsSilentHardwareVsyncRecovery() {
		VsyncEffectivenessMonitor monitor = new VsyncEffectivenessMonitor();
		long t = 1_000_000_000L;
		for (int i = 0; i <= VsyncEffectivenessMonitor.FAST_STREAK_TRIGGER; i++) {
			monitor.observeVsyncFrame(t, 240, false);
			t += 500_000L;
		}
		assertTrue(monitor.isBypassed());

		// Advance past REPROBE_INTERVAL_NS (15 s) while software-paced: monitor releases bypass to re-probe.
		t += VsyncEffectivenessMonitor.REPROBE_INTERVAL_NS + 1_000_000L;
		assertFalse(monitor.observeVsyncFrame(t, 240, true), "Monitor must periodically re-probe hardware VSync");
		assertFalse(monitor.isBypassed());

		// If hardware VSync is now actually syncing at 240 Hz, it stays un-bypassed.
		for (int i = 0; i < 40; i++) {
			t += 4_166_667L;
			assertFalse(monitor.observeVsyncFrame(t, 240, false));
		}
		assertFalse(monitor.isBypassed());
	}
}
