package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class Wave2TerrainPacingFrameBudgetTest {
	@Test
	void lightDrainPeekLeavesTheFullStreamingSliceForSnapshotsAndUploads() {
		FrameBudgetPacer pacer = new FrameBudgetPacer();
		long frameStart = 1_000_000_000L;
		long present = frameStart + 5_000_000L;
		long snapshotStart = frameStart + 2_000_000L;
		pacer.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 120);
		pacer.beginFrameWork(frameStart);
		pacer.setLatchedPresentTargetNs(present);

		assertEquals(present - 350_000L, pacer.peekStreamingDeadlineNs(frameStart));
		assertEquals(Long.MAX_VALUE, pacer.remainingStreamingHeadroomNs(frameStart));

		long deadline = pacer.resolveStreamingDeadlineNs(1, true, 1_000_000L, snapshotStart);
		assertEquals(snapshotStart + 1_000_000L, deadline);
		assertTrue(pacer.hasSnapshotStreamingHeadroom(true));
		pacer.recordStreamingWork(250_000L);
		assertEquals(deadline, pacer.peekStreamingDeadlineNs(snapshotStart + 500_000L));
		assertEquals(deadline, pacer.resolveStreamingDeadlineNs(1, true, 1_000_000L, snapshotStart + 500_000L));
		assertTrue(pacer.allowStreamingWork(1));
	}

	@Test
	void peekUsesTheFramePeriodWithoutAnExplicitPresentTarget() {
		FrameBudgetPacer pacer = new FrameBudgetPacer();
		long now = 1_000_000_000L;
		pacer.beginFrameWork(now);
		assertEquals(Long.MAX_VALUE, pacer.peekStreamingDeadlineNs(now));
		pacer.setActiveOwner(FrameBudgetPacer.PacerOwner.VANILLA, 100);
		assertEquals(now + 8_500_000L, pacer.peekStreamingDeadlineNs(now));
		assertEquals(Long.MAX_VALUE, pacer.remainingStreamingHeadroomNs(now));
	}
}
