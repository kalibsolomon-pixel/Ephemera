package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class VsyncEffectivenessMonitorTest {
	@Test
	void onlyCapsThatDivideTheRefreshRateFollowIt() {
		assertEquals(1, VsyncEffectivenessMonitor.refreshesPerFrame(240, 240));
		assertEquals(2, VsyncEffectivenessMonitor.refreshesPerFrame(120, 240));
		assertEquals(4, VsyncEffectivenessMonitor.refreshesPerFrame(60, 240));
		for (int cap : new int[]{0, 30, 100, 141, 200, 237, 239, 241, 260}) {
			assertEquals(0, VsyncEffectivenessMonitor.refreshesPerFrame(cap, 240), cap + " FPS");
		}
	}

	@Test
	void reflexCanControlFreeRunningLatestReadyOnlyAfterAsyncHandoff() {
		assertTrue(VsyncEffectivenessMonitor.presentationPacesInput(false, false, true, false));
		assertFalse(VsyncEffectivenessMonitor.presentationPacesInput(false, false, true, true));
		assertTrue(VsyncEffectivenessMonitor.presentationPacesInput(true, false, true, true));
		assertTrue(VsyncEffectivenessMonitor.presentationPacesInput(true, false, false, false));
		assertFalse(VsyncEffectivenessMonitor.presentationPacesInput(false, false, false, false));
	}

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
	void explicit240CapRecoversFromDriverBypassAfterTheQueueBurst() {
		for (int cap : new int[]{0, 240, 360}) {
			var monitor = new VsyncEffectivenessMonitor();
			long now = 1_000_000_000;
			monitor.observeVsyncFrame(now, 240, false, cap);
			for (int i = 0; i < 4; i++) {
				assertFalse(monitor.observeVsyncFrame(now += 500_000, 240, false, cap));
			}
			monitor.observePresentBlock(2_000_000, 240);
			// OpenGL intervals from a 240 Hz borderless camera pan.
			for (int us : new int[]{944, 1375, 1598, 578, 875, 862, 1345}) {
				assertFalse(monitor.observeVsyncFrame(now += us * 1000L, 240, false, cap));
			}
			assertEquals(cap == 240, monitor.observeVsyncFrame(now + 555_000, 240, false, cap));
		}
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

	@Test
	void genuineBypassWithNonBlockingPresentsStillTrips() {
		VsyncEffectivenessMonitor monitor = new VsyncEffectivenessMonitor();
		long t = 1_000_000_000L;
		// ~1666 fps on a 60 Hz display; each immediate present returns in ~0.15 ms.
		assertFalse(monitor.observeVsyncFrame(t, 60, false));
		monitor.observePresentBlock(150_000L, 60);
		for (int i = 1; i < VsyncEffectivenessMonitor.FAST_STREAK_TRIGGER; i++) {
			t += 600_000L;
			assertFalse(monitor.observeVsyncFrame(t, 60, false), "Should not trip early at frame " + i);
			monitor.observePresentBlock(150_000L, 60);
		}
		t += 600_000L;
		assertTrue(monitor.observeVsyncFrame(t, 60, false), "Non-blocking fast presents must still engage software pacing");

		// Software pacing at 60 fps with still non-blocking presents keeps the fallback latched.
		for (int i = 0; i < 60; i++) {
			t += 16_666_667L;
			assertTrue(monitor.observeVsyncFrame(t, 60, true));
			monitor.observePresentBlock(200_000L, 60);
		}
		assertTrue(monitor.isBypassed());
	}

	@Test
	void sub300MicrosecondPresentsNeverVetoTheFastStreak() {
		VsyncEffectivenessMonitor monitor = new VsyncEffectivenessMonitor();
		long t = 1_000_000_000L;
		monitor.observeVsyncFrame(t, 144, false);
		for (int i = 0; i < VsyncEffectivenessMonitor.FAST_STREAK_TRIGGER; i++) {
			monitor.observePresentBlock(290_000L, 144);
			t += 1_000_000L;
			monitor.observeVsyncFrame(t, 144, false);
		}
		assertTrue(monitor.isBypassed());
	}

	@Test
	void multiMonitor240HzVsyncMisreportedAs60HzNeverTrips() {
		VsyncEffectivenessMonitor monitor = new VsyncEffectivenessMonitor();
		long t = 1_000_000_000L;
		long period240 = 1_000_000_000L / 240; // ~4.167 ms, well under 70% of a 60 Hz period
		for (int i = 0; i < 2_000; i++) {
			assertFalse(monitor.observeVsyncFrame(t, 60, false), "False bypass at frame " + i);
			// ~1.67 ms CPU work, then present() blocks ~2.5 ms on the 240 Hz monitor's VBlank.
			monitor.observePresentBlock(2_500_000L, 60);
			t += period240;
		}
		assertFalse(monitor.isBypassed());
	}

	@Test
	void occasionalNonBlockingPresentsAmongVblankBlocksNeverTrip() {
		// Swapchain warmup or a mailbox-style spare image can let a few presents return early;
		// any VBlank-length block in every FAST_STREAK_TRIGGER window keeps VSync trusted.
		VsyncEffectivenessMonitor monitor = new VsyncEffectivenessMonitor();
		long t = 1_000_000_000L;
		long period240 = 1_000_000_000L / 240;
		for (int i = 0; i < 1_000; i++) {
			assertFalse(monitor.observeVsyncFrame(t, 60, false), "False bypass at frame " + i);
			boolean blocked = i % (VsyncEffectivenessMonitor.FAST_STREAK_TRIGGER - 1) == 0;
			monitor.observePresentBlock(blocked ? 1_500_000L : 100_000L, 60);
			t += period240;
		}
		assertFalse(monitor.isBypassed());
	}

	@Test
	void observePresentBlockResyncsOnceBypassedAndIgnoresNegativeDurations() {
		VsyncEffectivenessMonitor monitor = new VsyncEffectivenessMonitor();
		long t = 1_000_000_000L;
		for (int i = 0; i <= VsyncEffectivenessMonitor.FAST_STREAK_TRIGGER; i++) {
			monitor.observeVsyncFrame(t, 240, false);
			t += 500_000L;
		}
		assertTrue(monitor.isBypassed());
		monitor.observePresentBlock(-1L, 240);
		for (int i = 0; i < VsyncEffectivenessMonitor.RESYNC_STREAK_TRIGGER - 1; i++) {
			monitor.observePresentBlock(3_200_000L, 240);
			assertTrue(monitor.isBypassed());
		}
		monitor.observePresentBlock(3_200_000L, 240);
		assertFalse(monitor.isBypassed());
	}

	@Test
	void prePresentPacesUnderVsyncCoversSubRefreshTruthTable() {
		// VRR / G-Sync or sub-refresh cap under VSync: use two-stage pre-present pacing.
		assertTrue(VsyncEffectivenessMonitor.prePresentPacesUnderVsync(true, false, false, 141, 144));
		assertTrue(VsyncEffectivenessMonitor.prePresentPacesUnderVsync(true, false, false, 120, 240));
		// Cap >= refresh or uncapped -> false (VBlank caps the frame).
		assertFalse(VsyncEffectivenessMonitor.prePresentPacesUnderVsync(true, false, false, 144, 144));
		assertFalse(VsyncEffectivenessMonitor.prePresentPacesUnderVsync(true, false, false, 200, 144));
		assertFalse(VsyncEffectivenessMonitor.prePresentPacesUnderVsync(true, false, false, 0, 144));
		// FIFO_LATEST_READY, bypassed, VSync off, or unknown refresh -> false.
		assertFalse(VsyncEffectivenessMonitor.prePresentPacesUnderVsync(true, true, false, 141, 144));
		assertFalse(VsyncEffectivenessMonitor.prePresentPacesUnderVsync(true, false, true, 141, 144));
		assertFalse(VsyncEffectivenessMonitor.prePresentPacesUnderVsync(false, false, false, 141, 144));
		assertFalse(VsyncEffectivenessMonitor.prePresentPacesUnderVsync(true, false, false, 141, 0));
	}

	@Test
	void recoveryFollowsTheForegroundCapUpToDisplayRefresh() {
		assertTrue(VsyncEffectivenessMonitor.shouldSmoothRecovery(false, false, 230, 240, true, false));
		assertTrue(VsyncEffectivenessMonitor.shouldSmoothRecovery(false, false, 240, 240, true, false));
		assertTrue(VsyncEffectivenessMonitor.shouldSmoothRecovery(false, true, 240, 240, true, false));
		assertFalse(VsyncEffectivenessMonitor.shouldSmoothRecovery(false, false, 0, 240, true, false));
		assertFalse(VsyncEffectivenessMonitor.shouldSmoothRecovery(false, false, 250, 240, true, false));
		assertTrue(VsyncEffectivenessMonitor.shouldSmoothRecovery(true, true, 230, 240, true, false));
		assertTrue(VsyncEffectivenessMonitor.shouldSmoothRecovery(true, true, 141, 144, true, false));
		assertTrue(VsyncEffectivenessMonitor.shouldSmoothRecovery(true, true, 240, 240, true, false));
		assertFalse(VsyncEffectivenessMonitor.shouldSmoothRecovery(true, true, 250, 240, true, false));
		assertFalse(VsyncEffectivenessMonitor.shouldSmoothRecovery(true, true, 0, 240, true, false));
		assertFalse(VsyncEffectivenessMonitor.shouldSmoothRecovery(true, false, 230, 240, true, false));
		assertFalse(VsyncEffectivenessMonitor.shouldSmoothRecovery(true, true, 230, 240, false, false));
		assertFalse(VsyncEffectivenessMonitor.shouldSmoothRecovery(true, true, 230, 240, true, true));
	}

	@Test
	void asyncLatestReadyDoesNotQuantizeFreeRunningPresents() {
		assertFalse(VsyncEffectivenessMonitor.shouldQuantizeVsync(false, true, true, false, false, 0, true, false));
	}

	@Test
	void shouldQuantizeVsyncCoversHardwareVsyncAndUncappedFifoLatestReady() {
		// Standard hardware VSync (visible, not bypassed, no sub-refresh software cap): quantize.
		assertTrue(VsyncEffectivenessMonitor.shouldQuantizeVsync(true, false, false, false, false, 0, true, false));
		// Uncapped FIFO_LATEST_READY with VSync Off (e.g. synchronous tear-free fallback): quantize.
		assertTrue(VsyncEffectivenessMonitor.shouldQuantizeVsync(false, true, false, false, false, 0, true, false));
		// Explicit software FPS cap under FIFO_LATEST_READY with VSync Off: two-stage pacer owns cadence.
		assertFalse(VsyncEffectivenessMonitor.shouldQuantizeVsync(false, true, false, false, false, 240, true, false));
		// Plain uncapped IMMEDIATE/MAILBOX without FIFO_LATEST_READY: never quantize.
		assertFalse(VsyncEffectivenessMonitor.shouldQuantizeVsync(false, false, false, false, false, 0, true, false));
		// Bypassed VSync, software sub-refresh sleep, unfocused, or minimized: never quantize.
		assertFalse(VsyncEffectivenessMonitor.shouldQuantizeVsync(true, false, false, true, false, 0, true, false));
		assertFalse(VsyncEffectivenessMonitor.shouldQuantizeVsync(true, false, false, false, true, 120, true, false));
		assertFalse(VsyncEffectivenessMonitor.shouldQuantizeVsync(false, true, false, false, false, 0, false, false));
		assertFalse(VsyncEffectivenessMonitor.shouldQuantizeVsync(false, true, false, false, false, 0, true, true));
	}
}
