package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class LatestReadyOverlapTest {
	@Test
	void oneLateRenderDoesNotForceTwelveSynchronousFrames() {
		var overlap = new LatestReadyOverlap();
		long t = 1_000_000_000L;
		for (int i = 0; i < 13; i++) overlap.onPresent(t += 1_550_000, 240);
		assertTrue(overlap.onPresent(t += 9_850_000, 240, true));
		assertTrue(overlap.onPresent(t += 1_550_000, 240));
		assertFalse(overlap.onPresent(t += 9_850_000, 240, false), "Acquisition stalled");
		for (int i = 0; i < 13; i++) overlap.onPresent(t += 1_550_000, 240);
		assertTrue(overlap.onPresent(t += 9_850_000, 240, true));
		assertFalse(overlap.onPresent(t += 9_850_000, 240, true), "Sustained slow rendering");
	}

	@Test
	void uncappedPanOnlyOverlapsAfterTheDriverStopsBlocking() {
		var overlap = new LatestReadyOverlap();
		long t = 1_000_000_000L;
		for (long dt : new long[]{4_243_000, 4_326_600, 4_059_900, 4_599_900, 4_959_500, 3_048_300,
				4_364_100, 3_970_900, 5_043_400, 3_152_800, 4_382_600, 4_079_200}) {
			assertFalse(overlap.onPresent(t += dt, 240));
		}
		for (int i = 0; i < 11; i++) assertFalse(overlap.onPresent(t += 1_500_000, 240));
		assertTrue(overlap.onPresent(t += 1_500_000, 240));
		assertTrue(overlap.onPresent(t += 2_800_000, 240));
		assertFalse(overlap.onPresent(t += 4_100_000, 240));
		assertFalse(overlap.onPresent(t += 700_000, 240));
	}

	@Test
	void capRefreshAndSwapchainChangesRequireFreshEvidence() {
		for (int hz : new int[]{60, 144, 240, 360}) {
			var overlap = new LatestReadyOverlap();
			long t = 1_000_000_000L;
			for (int i = 0; i < 32; i++) assertFalse(overlap.onPresent(t += 700_000, 0));
			for (int i = 0; i < 12; i++) assertFalse(overlap.onPresent(t += 700_000, hz));
			assertTrue(overlap.onPresent(t += 700_000, hz));
			assertFalse(overlap.onPresent(t += 700_000, 0));
			for (int i = 0; i < 13; i++) overlap.onPresent(t += 700_000, hz);
			assertFalse(overlap.onPresent(t += 700_000, hz + 1));
			for (int i = 0; i < 13; i++) overlap.onPresent(t += 700_000, hz + 1);
			overlap.reset();
			assertFalse(overlap.onPresent(t += 700_000, hz + 1));
		}
	}

	@Test
	void fastFramesMustBeConsecutiveEvenAcrossClockDiscontinuities() {
		var overlap = new LatestReadyOverlap();
		for (int i = 0; i < 12; i++) assertFalse(overlap.onPresent(i * 1_000_000L, 240));
		assertFalse(overlap.onPresent(14_000_000L, 240));
		for (int i = 1; i < 12; i++) assertFalse(overlap.onPresent(14_000_000L + i * 1_000_000L, 240));
		assertTrue(overlap.onPresent(26_000_000L, 240));
		assertFalse(overlap.onPresent(26_000_000L, 240));
		assertFalse(overlap.onPresent(0L, 240));
		for (int i = 1; i < 12; i++) assertFalse(overlap.onPresent(i * 1_000_000L, 240));
		assertTrue(overlap.onPresent(12_000_000L, 240));
	}
}
