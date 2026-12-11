package com.ephemera.core.diagnostics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class FrameBudgetTest {
	@Test
	void sixtyHzVsyncTreatsOnTargetFramesAsGood() {
		float budget = FrameBudget.budgetMs(0, true, 60);
		assertEquals(1000.0f / 60.0f, budget, 0.01f);
		assertEquals(FrameBudget.Band.GOOD, FrameBudget.frameTimeBand(16.8f, budget));
		assertEquals(FrameBudget.Band.GOOD, FrameBudget.frameTimeBand(18.0f, budget));
		assertEquals(FrameBudget.Band.WARN, FrameBudget.frameTimeBand(24.0f, budget));
		assertEquals(FrameBudget.Band.BAD, FrameBudget.frameTimeBand(40.0f, budget));
		assertEquals(FrameBudget.Band.GOOD, FrameBudget.lowFpsBand(58.0, 60));
		assertEquals(FrameBudget.Band.WARN, FrameBudget.lowFpsBand(42.0, 60));
		assertEquals(FrameBudget.Band.BAD, FrameBudget.lowFpsBand(35.0, 60));
	}

	@Test
	void explicitCapBelow120UsesCapBudget() {
		float budget100 = FrameBudget.budgetMs(100, false, 240);
		assertEquals(10.0f, budget100, 0.001f);
		assertEquals(FrameBudget.Band.GOOD, FrameBudget.frameTimeBand(10.0f, budget100));
		assertEquals(FrameBudget.Band.GOOD, FrameBudget.frameTimeBand(10.9f, budget100));
		assertEquals(FrameBudget.Band.WARN, FrameBudget.frameTimeBand(14.0f, budget100));
		assertEquals(FrameBudget.Band.BAD, FrameBudget.frameTimeBand(16.0f, budget100));
	}

	@Test
	void capAndVsyncUsesTighterTarget() {
		assertEquals(141, FrameBudget.targetFps(141, true, 144));
		assertEquals(60, FrameBudget.targetFps(144, true, 60));
	}

	@Test
	void uncappedOrUnknownRefreshFallsBackToLegacyBands() {
		assertEquals(0, FrameBudget.targetFps(0, false, 240));
		assertEquals(0, FrameBudget.targetFps(0, true, 0));
		assertEquals(0.0f, FrameBudget.budgetMs(0, true, 0));

		assertEquals(FrameBudget.Band.GOOD, FrameBudget.frameTimeBand(6.9f, 0.0f));
		assertEquals(FrameBudget.Band.WARN, FrameBudget.frameTimeBand(8.4f, 0.0f));
		assertEquals(FrameBudget.Band.WARN, FrameBudget.frameTimeBand(16.6f, 0.0f));
		assertEquals(FrameBudget.Band.BAD, FrameBudget.frameTimeBand(16.7f, 0.0f));

		assertEquals(FrameBudget.Band.GOOD, FrameBudget.lowFpsBand(60.0, 0));
		assertEquals(FrameBudget.Band.WARN, FrameBudget.lowFpsBand(45.0, 0));
		assertEquals(FrameBudget.Band.BAD, FrameBudget.lowFpsBand(29.0, 0));
	}

	@Test
	void nonFiniteInputsNeverThrow() {
		assertEquals(FrameBudget.Band.BAD, FrameBudget.frameTimeBand(Float.NaN, 16.67f));
		assertEquals(FrameBudget.Band.BAD, FrameBudget.lowFpsBand(Double.NaN, 60));
		assertEquals(FrameBudget.Band.BAD, FrameBudget.lowFpsBand(0.0, 60));
	}

	@Test
	void heldPeakRisesInstantlyClampsCeilingAndDecaysSmoothly() {
		// Initial rise is instant and clamped to ceiling
		assertEquals(45.0f, FrameBudget.heldPeakMs(0.0f, 45.0f, 0.016, 20.0f, 100.0f), 1e-4f);
		assertEquals(100.0f, FrameBudget.heldPeakMs(45.0f, 350.0f, 0.016, 20.0f, 100.0f), 1e-4f);

		// When the spike scrolls off, peak decays gradually instead of jumping straight back to floor
		float afterOneFrame = FrameBudget.heldPeakMs(60.0f, 12.0f, 0.016, 20.0f, 100.0f);
		assertTrue(afterOneFrame < 60.0f && afterOneFrame > 55.0f,
			"Single 16 ms frame should decay only slightly from 60 ms; got " + afterOneFrame);

		// After several seconds of calm frames, settles down to the floor
		float peak = 60.0f;
		for (int i = 0; i < 240; i++) {
			peak = FrameBudget.heldPeakMs(peak, 10.0f, 1.0 / 60.0, 20.0f, 100.0f);
		}
		assertEquals(20.0f, peak, 0.1f);
	}
}
