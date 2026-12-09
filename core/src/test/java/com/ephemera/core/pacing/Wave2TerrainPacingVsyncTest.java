package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class Wave2TerrainPacingVsyncTest {
	@Test
	void softwarePacingSurvivesTimedReprobesAndRecoversOnSustainedPresentBlocking() {
		VsyncEffectivenessMonitor monitor = new VsyncEffectivenessMonitor();
		int refreshHz = 240;
		long now = 1_000_000_000L;
		for (int i = 0; i <= VsyncEffectivenessMonitor.FAST_STREAK_TRIGGER; i++) {
			monitor.observeVsyncFrame(now, refreshHz, false);
			now += 500_000L;
		}
		assertTrue(monitor.isBypassed());
		long periodNs = 1_000_000_000L / refreshHz;
		for (int i = 0; i < 40 * refreshHz; i++) {
			assertTrue(monitor.observeVsyncFrame(now, refreshHz, true));
			monitor.observePresentBlockWhileBypassed(50_000L, refreshHz);
			now += periodNs;
		}

		for (int attempt = 0; attempt < 2; attempt++) {
			for (int i = 1; i < VsyncEffectivenessMonitor.RESYNC_STREAK_TRIGGER; i++) {
				assertTrue(monitor.observeVsyncFrame(now, refreshHz, true));
				monitor.observePresentBlockWhileBypassed(3_200_000L, refreshHz);
				assertTrue(monitor.isBypassed());
				now += periodNs;
			}
			if (attempt == 0) {
				monitor.observePresentBlockWhileBypassed(0L, refreshHz);
			}
		}
		monitor.observePresentBlockWhileBypassed(3_200_000L, refreshHz);
		assertFalse(monitor.observeVsyncFrame(now, refreshHz, true));
	}
}
