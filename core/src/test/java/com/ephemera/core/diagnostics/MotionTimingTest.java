package com.ephemera.core.diagnostics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MotionTimingTest {
	@Test
	void motionIncludesTheChangeInRenderSampleOffset() {
		var timing = new MotionTiming();
		timing.frame(0, 0.5, 0);
		timing.frame(1_300_000, 0.6, 700_000);
		timing.frame(1_900_000, 1.3, 0);
		assertEquals(0, timing.peak().gapMs(), 1e-6);
		timing.suspend();
		timing.frame(10_000_000, 0.5, 500_000);
		timing.frame(10_500_000, 1, 0);
		assertEquals(0, timing.peak().gapMs(), 1e-6);
	}

	@Test
	void delayedWalkingStepIsPairedWithItsOwnFrame() {
		var timing = new MotionTiming();
		timing.frame(0, 4.167);
		timing.frame(14_711_000, 4.22);
		timing.frame(18_831_000, 14.861);
		timing.frame(38_831_000, 20);
		assertEquals(4.12, timing.peak().frameMs(), 1e-5);
		assertEquals(14.861, timing.peak().motionMs(), 1e-5);
		assertEquals(10.741, timing.peak().gapMs(), 1e-5);
	}

	@Test
	void chartShowsPairedSamplesInOrderEvenAfterTheRingWraps() {
		var timing = new MotionTiming();
		assertNull(timing.timeline());
		for (int i = 0; i <= 610; i++) timing.frame(i * 4_000_000L, i == 40 ? 8 : 4);
		timing.suspend();
		var view = timing.timeline();
		assertSame(view, timing.timeline());
		assertEquals(1, view.largest());
		assertEquals(timing.peak(), view.pair(1));
		assertEquals(8, view.scale());
		timing.frame(3_000_000_000L, 4);
		timing.frame(3_004_000_000L, 13);
		assertEquals(39, timing.timeline().largest());
		assertEquals(1, view.largest());
	}

	@Test
	void skipsGapsAndDropsOldPeaks() {
		var timing = new MotionTiming();
		timing.frame(0, 4);
		timing.frame(4_000_000, 0);
		timing.suspend();
		timing.frame(100_000_000, 4);
		timing.frame(104_000_000, Double.NaN);
		timing.frame(200_000_000, 4);
		assertEquals(4, timing.peak().gapMs());
		for (int i = 1; i <= 600; i++) timing.frame(200_000_000L + i * 4_000_000L, 4);
		assertEquals(0, timing.peak().gapMs());
		timing.reset();
		assertNull(timing.peak());
	}
}
