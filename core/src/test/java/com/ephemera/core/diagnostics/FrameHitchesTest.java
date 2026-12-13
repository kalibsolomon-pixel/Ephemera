package com.ephemera.core.diagnostics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class FrameHitchesTest {
	private final FrameHitches events = new FrameHitches();

	@Test
	void uncappedUsesDisplayPeriodAndOnlyReportsCollectionsOnLongFrames() {
		assertNull(events.snapshot());
		events.frame(0, 0, 240, 0);
		events.frame(6_250_000, 0, 240, 1);
		assertEquals(new FrameHitches.Snapshot(240, 0, 0, 0), events.snapshot());
		events.frame(13_250_000, 0, 240, 1);
		events.frame(25_250_000, 0, 240, 3);
		assertEquals(new FrameHitches.Snapshot(240, 2, 1, 12), events.snapshot());
	}

	@Test
	void changingTheEffectiveBudgetDiscardsOldEvents() {
		events.frame(0, 240, 240, 1);
		events.frame(10_000_000, 360, 240, 1);
		assertEquals(1, events.snapshot().count());
		events.frame(20_000_000, 120, 240, 2);
		assertNull(events.snapshot());
		events.frame(30_000_000, 120, 240, 3);
		assertEquals(0, events.snapshot().count());
		events.frame(40_000_000, 0, 0, 3);
		assertNull(events.snapshot());
	}

	@Test
	void menuFreezesResultsAndResumeDoesNotCountTheGap() {
		events.frame(0, 240, 0, -1);
		events.frame(8_000_000, 240, 0, -1);
		events.suspend();
		assertEquals(new FrameHitches.Snapshot(240, 1, -1, 8), events.snapshot());
		events.frame(10_007_999_999L, 240, 0, -1);
		assertEquals(1, events.snapshot().count());
		events.frame(10_008_000_000L, 240, 0, -1);
		assertEquals(0, events.snapshot().count());
		events.reset();
		assertNull(events.snapshot());
	}

	@Test
	void timelineFreezesInMenusAndGroupsBurstsByEndTime() {
		assertNull(events.timeline());
		events.frame(0, 240, 240, 1);
		events.frame(8_000_000L, 240, 240, 2);
		events.frame(20_000_000L, 240, 240, 2);
		events.frame(208_000_000L, 240, 240, 2);
		events.suspend();
		var history = events.timeline();
		int latest = FrameHitches.Timeline.BINS - 1;
		assertSame(history, events.timeline());
		assertEquals(8, history.peakMs(latest - 1));
		assertEquals(1, history.withGc(latest - 1));
		assertEquals(2, history.count(latest));
		assertEquals(0, history.withGc(latest));
		assertEquals(188, history.peakMs(latest));
		events.frame(10_008_000_000L, 240, 240, 3);
		// The event at 8 ms has expired. Both remaining events are 9.8 to 10 seconds old.
		assertEquals(2, events.timeline().count(0));
		assertEquals(188, events.timeline().peakMs(0));
		assertEquals(0, events.timeline().withGc(0));
		assertEquals(1, history.withGc(latest - 1));
		events.reset();
		assertNull(events.timeline());
	}

	@Test
	void mixedBinsKeepBothTheCollectionPeakAndTheUnrelatedPeak() {
		events.frame(0, 240, 240, 0);
		events.frame(16_000_000L, 240, 240, 0);
		events.frame(25_000_000L, 240, 240, 1);
		events.frame(35_000_000L, 240, 240, 1);
		int last = FrameHitches.Timeline.BINS - 1;
		var history = events.timeline();
		assertEquals(3, history.count(last));
		assertEquals(16, history.peakMs(last));
		assertEquals(16, history.otherPeakMs(last));
		assertEquals(9, history.gcPeakMs(last));
		assertEquals(1, history.withGc(last));
	}

	@Test
	void boundedHistoryWrapsWithoutOverwritingRecentHitches() {
		for (int i = 0; i <= 20_000; i++) events.frame(i * 2_000_000L, 1000, 1000, i / 2);
		assertEquals(new FrameHitches.Snapshot(1000, 5000, 2500, 2), events.snapshot());
		for (int i = 0; i < FrameHitches.Timeline.BINS; i++) {
			assertEquals(100, events.timeline().count(i));
			assertEquals(50, events.timeline().withGc(i));
		}
		events.frame(1, 1000, 1000, 0);
		assertNull(events.snapshot());
	}
}
