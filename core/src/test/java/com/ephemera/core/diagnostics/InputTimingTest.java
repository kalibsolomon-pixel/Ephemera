package com.ephemera.core.diagnostics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class InputTimingTest {
	@Test
	void measuresOnlyValidMotionAndRollsThePercentileWindow() {
		var timing = new InputTiming();
		timing.motion(0, 1, true);
		timing.motion(5, 4, true);
		timing.motion(1, 1_000_000_002, true);
		assertTrue(Double.isNaN(timing.snapshot().mouseAgeMs()));
		for (int i = 1; i <= 600; i++) timing.motion(1, 1 + i * 1_000_000L, i % 2 == 0);
		assertEquals(570, timing.snapshot().mouseAgeMs());
		for (int i = 0; i < 600; i++) timing.motion(1, 125_001, false);
		assertEquals(0.125, timing.snapshot().mouseAgeMs());
		assertEquals(1200, timing.snapshot().motionFrames());
		assertEquals(300, timing.snapshot().lateFrames());
	}

	@Test
	void scopesKeyEventsAndCostToExtraPolls() {
		var timing = new InputTiming();
		timing.beforeTick(200_000, false);
		timing.keyEvent();
		timing.beforeTick(800_000, true);
		timing.keyEvent();
		timing.endPoll(60_000);
		timing.keyEvent();
		var snapshot = timing.snapshot();
		assertEquals(1, snapshot.keyEvents());
		assertEquals(1, snapshot.polls());
		assertEquals(0.8, snapshot.tickGapMs());
		assertEquals(0.06, snapshot.pollCostMs());
		timing.reset();
		assertTrue(Double.isNaN(timing.snapshot().tickGapMs()));
		assertEquals(0, timing.snapshot().polls());
	}
}
