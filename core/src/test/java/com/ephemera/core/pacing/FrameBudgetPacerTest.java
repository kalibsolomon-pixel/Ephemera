package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class FrameBudgetPacerTest {
	@Test
	void uploadBacklogCannotCrossACapTransition() {
		var pacer = new FrameBudgetPacer();
		for (int fps : new int[]{0, 60, 0}) {
			pacer.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, fps);
			long now = (pacer.frameSequence() + 1) * 16_666_667;
			pacer.beginFrameWork(now);
			assertFalse(pacer.reserveUploadSlice(false));
			assertTrue(pacer.reserveUploadSlice(true));
			pacer.resolveStreamingDeadlineNs(4, true, 1_000_000, now);
			pacer.recordStreamingWork(1_000_000);
			pacer.recordUploadBacklog();
		}
	}

	@Test
	void expensiveUploadBacklogReservesOnlyTheNextFramesLastQuarter() {
		var pacer = new FrameBudgetPacer();
		pacer.beginFrameWork(1);
		pacer.resolveStreamingDeadlineNs(4, true, 1_000_000, 1);
		pacer.recordStreamingWork(749_999);
		pacer.recordUploadBacklog();
		pacer.beginFrameWork(2_000_001);
		assertFalse(pacer.reserveUploadSlice(false), "cheap overflow keeps the full snapshot budget");
		assertTrue(pacer.reserveUploadSlice(true));
		pacer.resolveStreamingDeadlineNs(4, true, 1_000_000, 2_000_001);
		pacer.recordStreamingWork(750_000);
		pacer.recordUploadBacklog();
		assertFalse(pacer.reserveUploadSlice(false));
		pacer.beginFrameWork(4_000_001);
		boolean reserve = pacer.reserveUploadSlice(false);
		assertTrue(reserve);
		pacer.resolveStreamingDeadlineNs(4, true, 1_000_000, 4_000_001);
		pacer.recordStreamingWork(750_000);
		assertFalse(pacer.hasSnapshotStreamingHeadroom(reserve));
		assertTrue(pacer.allowSnapshotStreamingWork(2, reserve), "near priority floor survives");
		assertEquals(250_000, pacer.remainingStreamingHeadroomNs(4_750_001));
		pacer.beginFrameWork(6_000_001);
		assertFalse(pacer.reserveUploadSlice(false));
		pacer.resolveStreamingDeadlineNs(4, true, 1_000_000, 6_000_001);
		pacer.recordStreamingWork(1_200_000);
		pacer.recordUploadBacklog();
		pacer.reset();
		pacer.beginFrameWork(8_000_001);
		assertFalse(pacer.reserveUploadSlice(false));
	}

	@Test
	void drainingStagingRequiresRenewedPressureEveryFrame() {
		var pacer = new FrameBudgetPacer();
		pacer.beginFrameWork(1);
		pacer.requestStagingDrain();
		assertFalse(pacer.drainingStaging());
		pacer.beginFrameWork(4_000_001);
		assertTrue(pacer.drainingStaging());
		pacer.beginFrameWork(8_000_001);
		assertFalse(pacer.drainingStaging());
		pacer.requestStagingDrain();
		pacer.reset();
		pacer.beginFrameWork(12_000_001);
		assertFalse(pacer.drainingStaging());
	}

	@Test
	void uncappedPacketSpikeLeavesOnlyAProgressSliceForStreaming() {
		var frame = new FrameBudgetPacer();
		frame.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 0);
		long t = 1_000_000_000L;
		for (int i = 0; i < 32; i++, t += 1_550_000) {
			frame.beginFrameWork(t);
			frame.endFrameWork(t + 1_300_000);
		}
		frame.beginFrameWork(t);
		frame.resolveStreamingDeadlineNs(4, true, Long.MAX_VALUE, t + 3_500_000);
		assertTrue(frame.frameStreamingBudgetNs() <= 500_000);
		assertTrue(frame.allowStreamingWork(1));
		frame.recordStreamingWork(510_000);
		assertFalse(frame.allowStreamingWork(1));
		frame.beginFrameWork(t + 5_000_000);
		frame.resolveStreamingDeadlineNs(4, true, Long.MAX_VALUE, t + 5_100_000);
		assertEquals(1_000_000, frame.frameStreamingBudgetNs());
	}

	@Test
	void extraSynchronousEditsRespectHighRefreshAndLateFrames() {
		var budget = new FrameBudgetPacer();
		long start = 10_000_000L;
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 480);
		budget.beginFrameWork(start);
		assertTrue(budget.allowAdditionalSyncCompile(start, start + 200_000L));
		assertFalse(budget.allowAdditionalSyncCompile(start, start + 550_000L));
		assertFalse(budget.allowAdditionalSyncCompile(start + 1_700_000L, start + 1_720_000L));
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.VANILLA, 0);
		assertTrue(budget.allowAdditionalSyncCompile(start, start + 999_999L));
		assertFalse(budget.allowAdditionalSyncCompile(start, start + 1_000_000L));
	}

	@Test
	void shortUploadFinishingAtThePresentCushionStopsTheNextTerrainTask() {
		var budget = new FrameBudgetPacer();
		long start = 1_000_000_000L;
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240);
		budget.beginFrameWork(start);
		budget.setLatchedPresentTargetNs(start + 450_000L);
		long deadline = budget.resolveStreamingDeadlineNs(4, true, Long.MAX_VALUE, start);
		assertTrue(deadline > start && deadline - start < 250_000L);
		budget.recordStreamingWork(deadline - start);
		assertFalse(budget.allowStreamingWork(1));
		assertFalse(budget.allowStreamingWork(2));
		assertFalse(budget.hasSnapshotStreamingHeadroom(true));
		assertTrue(budget.isSnapshotBudgetExhausted(2, true));
	}

	@Test
	void measuredCompletionTimeGatesSnapshotsAndUploadsWithoutChargingGapsAsWork() {
		for (var owner : FrameBudgetPacer.PacerOwner.values()) {
			for (int fps : new int[]{60, 144, 240, 360, 500, 0}) {
				var budget = new FrameBudgetPacer();
				long start = 1_000_000_000L;
				budget.setActiveOwner(owner, fps);
				budget.beginFrameWork(start);
				long deadline = budget.resolveStreamingDeadlineNs(4, true, Long.MAX_VALUE, start);
				long finish = fps == 0 ? start + 10_000_000L : deadline;
				budget.recordStreamingWork(finish - 20_000, finish - 10_000);
				assertTrue(budget.hasSnapshotStreamingHeadroom(true));
				assertTrue(budget.allowStreamingWork(1));
				budget.recordStreamingWork(finish - 5_000, finish);
				assertEquals(15_000L, budget.frameStreamingSpentNs());
				assertEquals(2, budget.frameStreamingItemsDone());
				assertEquals(fps == 0, budget.allowSnapshotStreamingWork(4, true));
				assertEquals(fps == 0, budget.allowStreamingWork(1));
				assertEquals(fps != 0, budget.isSnapshotBudgetExhausted(4, true));
				assertEquals(fps == 0 ? 0 : 2, budget.frameStreamingThrottled());
			}
		}
	}

	@Test
	void measuredBurstFollowsTheSuppliedClockThroughFrameAndStageChanges() {
		var budget = new FrameBudgetPacer();
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240);
		// Simulate a past capture. Mixing in the current system clock would
		// prematurely stop the replay at the old eight-item refresh boundary.
		long start = System.nanoTime() - 5_000_000_000L;
		for (int frame = 0; frame < 240; frame++, start += 4_166_667L) {
			budget.beginFrameWork(start);
			long deadline = budget.resolveStreamingDeadlineNs(4, true, Long.MAX_VALUE, start);
			long now = start;
			for (int i = 0; i < 32; i++) {
				assertTrue(budget.hasSnapshotStreamingHeadroom(true));
				budget.recordStreamingWork(now, now + 10_000);
				now += 15_000;
			}
			assertEquals(deadline, budget.resolveStreamingDeadlineNs(4, true, Long.MAX_VALUE, deadline - 1));
			assertTrue(budget.allowStreamingWork(1));
			budget.recordStreamingWork(deadline - 1, deadline + frame);
			assertFalse(budget.allowStreamingWork(1));
			assertEquals(320_001L + frame, budget.frameStreamingSpentNs());
		}
	}

	@Test
	void bufferedInputWaitIsExcludedFromCpuCostButStillConsumesThisFramesTime() {
		var budget = new FrameBudgetPacer();
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240);
		long start = 1_000_000_000L;
		budget.beginFrameWork(start);
		long before = budget.computeUploadBudgetNs(8, true, start + 2_500_000L);
		assertEquals(before - 400_000L, budget.computeUploadBudgetNs(8, true, start + 2_900_000L));
		budget.endFrameWork(start + 2_900_000L, 400_000L);
		budget.beginFrameWork(start + 4_166_667L);
		assertEquals(before, budget.computeUploadBudgetNs(8, true, start + 4_166_667L));
	}

	@Test
	void clearCadenceResumesFrameAndJitterEstimatesAfterTwoStageCappedFrames() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		long t = 1_000_000_000L;
		long capped = 1_000_000_000L / 60;
		// Two-stage capped at 60 fps: present-anchored cadence drives the estimates.
		for (int i = 0; i < 20; i++) {
			budget.beginFrameWork(t);
			budget.observeCadenceTimestamp(t + capped / 2);
			t += capped;
		}
		assertEquals(16.67, budget.meanFrameMs(), 0.1);

		// Without clearCadence, uncapped frame heads at 2 ms never move the estimates.
		FrameBudgetPacer frozen = new FrameBudgetPacer();
		long ft = 1_000_000_000L;
		frozen.beginFrameWork(ft);
		frozen.observeCadenceTimestamp(ft);
		frozen.observeCadenceTimestamp(ft + capped);
		for (int i = 0; i < 10; i++) {
			ft += 2_000_000L;
			frozen.beginFrameWork(ft);
		}
		assertEquals(16.67, frozen.meanFrameMs(), 0.1, "Stale cadence reference freezes ewmaFrameNs");

		// Switch to uncapped / VSync: clearing the cadence lets frame heads update immediately,
		// including the jitter estimate on an irregular frame.
		budget.clearCadence();
		double before = budget.meanFrameMs();
		budget.beginFrameWork(t);
		t += 2_000_000L;
		budget.clearCadence();
		budget.beginFrameWork(t);
		assertTrue(budget.meanFrameMs() < before, "ewmaFrameNs must resume on the first uncapped frame");
		double jitterBefore = budget.jitterMs();
		for (int i = 0; i < 30; i++) {
			t += (i % 2 == 0) ? 1_000_000L : 5_000_000L;
			budget.clearCadence();
			budget.beginFrameWork(t);
		}
		assertTrue(budget.meanFrameMs() < 5.0, "ewmaFrameNs converges to uncapped cadence, got " + budget.meanFrameMs());
		assertTrue(budget.jitterMs() > jitterBefore, "ewmaJitterNs must track uncapped frame variance");
	}

	@Test
	void externalAuroraPacerTakesOwnershipAndDrivesTighterUploadBudget() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		long t = 1_000_000_000L;

		budget.reportExternalPacer(true, 240, 2_000_000L, t);
		assertTrue(budget.isExternalPacerActive(t + 10_000_000L));
		assertEquals(FrameBudgetPacer.PacerOwner.AURORA, budget.owner());
		assertEquals(240, budget.effectiveTargetFps(t + 10_000_000L, 0));

		// Configured max is 8 ms, but at 240 fps (4.16 ms period) upload budget must tighten well under 2 ms.
		budget.beginFrameWork(t);
		budget.endFrameWork(t + 1_500_000L);
		budget.beginFrameWork(t + 4_166_000L);
		long uploadBudgetNs = budget.computeUploadBudgetNs(8, true, t + 4_666_000L);
		assertTrue(uploadBudgetNs <= 1_500_000L && uploadBudgetNs >= 500_000L,
			"Expected tight upload budget at 240 fps, got " + uploadBudgetNs);
	}

	@Test
	void alwaysAllowsAtLeastOneSectionUploadPerFrame() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		assertTrue(budget.allowSectionUpload(0, 10_000_000L, 500_000L));
		assertFalse(budget.allowSectionUpload(1, 600_000L, 500_000L));
		assertEquals(1L, budget.throttledUploadCount());
	}

	@Test
	void expiresStaleExternalPacerOwnershipCleanly() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		budget.reportExternalPacer(true, 144, 0L, 1_000_000_000L);
		assertTrue(budget.isExternalPacerActive(2_500_000_000L));
		assertFalse(budget.isExternalPacerActive(3_500_000_000L));
	}

	@Test
	void cappedFrameDoesNotInflateUploadBudgetPastRemainingHeadroom() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		long t = 1_000_000_000L;
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240); // 4.166 ms period, ~694 us cushion
		budget.beginFrameWork(t);
		budget.endFrameWork(t + 3_300_000L); // 3.30 ms typical work -> only ~172 us headroom left!
		budget.beginFrameWork(t + 4_166_666L);
		long uploadBudgetNs = budget.computeUploadBudgetNs(4, true, t + 4_166_666L + 3_300_000L);
		assertTrue(uploadBudgetNs <= 175_000L && uploadBudgetNs >= 0L,
			"240 FPS frame with ~172 us headroom must NOT receive a 500 us floor; got " + uploadBudgetNs);
	}

	@Test
	void lateStageOneWakeLeavesTimeForDrawingAfterAChunkBurst() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240);
		long start = 1_000_000_000L;
		// Previous frame took 1.4 ms, of which 0.3 ms was streaming.
		budget.beginFrameWork(start);
		budget.setLatchedPresentTargetNs(start + 1_800_000L);
		budget.resolveStreamingDeadlineNs(4, true, Long.MAX_VALUE, start + 200_000L);
		budget.recordStreamingWork(300_000L);
		budget.endFrameWork(start + 1_400_000L);

		start += 4_166_667L;
		budget.beginFrameWork(start);
		long present = start + 1_800_000L;
		budget.setLatchedPresentTargetNs(present);
		long now = start + 200_000L;
		budget.resolveStreamingDeadlineNs(4, true, Long.MAX_VALUE, now);
		long available = budget.remainingStreamingHeadroomNs(now);
		assertTrue(available >= 300_000L, "Do not reserve the previous chunk cost twice");
		assertTrue(now + available + 900_000L <= present, "Chunk burst crowds out the remaining draw work");
		budget.recordStreamingWork(200_000L);
		budget.resolveStreamingDeadlineNs(4, true, Long.MAX_VALUE, now + 800_000L);
		assertTrue(budget.remainingStreamingHeadroomNs(now + 800_000L) > 0L,
			"Drawing between stages should not consume the reserved GPU upload slice");
	}

	@Test
	void sharedStreamingDeadlineSpansSnapshotsAndUploadsWithoutStacking() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		long t0 = 5_000_000_000L;
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240);
		budget.beginFrameWork(t0);
		budget.endFrameWork(t0 + 2_500_000L);

		long f2 = t0 + 4_166_666L;
		budget.beginFrameWork(f2);
		long stage1Start = f2 + 500_000L;
		long d1 = budget.resolveStreamingDeadlineNs(4, true, 4_000_000L, stage1Start);
		// Second stage later in the same frame receives the EXACT SAME latched deadline.
		long d2 = budget.resolveStreamingDeadlineNs(4, true, 4_000_000L, stage1Start + 400_000L);
		assertEquals(d1, d2);

		// Snapshot stage does 2 items and hits the shared deadline.
		assertTrue(budget.allowStreamingWork(stage1Start, d1, 2));
		budget.recordStreamingWork();
		assertTrue(budget.allowStreamingWork(stage1Start + 100_000L, d1, 2));
		budget.recordStreamingWork();

		// Once past the shared deadline, mesh uploads immediately stop instead of claiming a second budget.
		assertFalse(budget.allowStreamingWork(d1 + 1L, d2, 1));
		assertEquals(1, budget.frameStreamingThrottled());

		// Next frame resets the shared streaming state cleanly.
		budget.beginFrameWork(f2 + 4_166_666L);
		assertEquals(0, budget.frameStreamingItemsDone());
		assertEquals(0, budget.frameStreamingThrottled());
		assertEquals(0L, budget.frameStreamingSpentNs());
	}

	@Test
	void uncappedNonStreamingWorkBetweenStagesDoesNotStarveGpuUploads() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		long t0 = 8_000_000_000L;
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.VANILLA, 0); // uncapped
		budget.beginFrameWork(t0);
		budget.endFrameWork(t0 + 400_000L);

		long f2 = t0 + 500_000L;
		budget.beginFrameWork(f2);
		long d1 = budget.resolveStreamingDeadlineNs(4, true, 4_000_000L, f2);
		assertEquals(Long.MAX_VALUE, d1);
		// Sub-ms uncapped frame clamps cleanly to the 1.0 ms floor so bursts finish without plan-reuse thrash.
		assertEquals(1_000_000L, budget.frameStreamingBudgetNs());

		// Stage 1 spends 0.80 ms on snapshots (exceeds 75% snapshot reserve of 0.75 ms out of 1.0 ms).
		assertTrue(budget.allowSnapshotStreamingWork(1, true));
		budget.recordStreamingWork(800_000L);
		assertFalse(budget.allowSnapshotStreamingWork(1, true));

		// Even if 10 ms of unrelated entity/world work happened before stage 2, GPU uploads still
		// have the reserved 0.20 ms slice of the shared 1.0 ms budget.
		assertTrue(budget.allowStreamingWork(f2 + 10_000_000L, d1, 1));
		budget.recordStreamingWork(250_000L);

		// Now shared spent time (1.05 ms) exceeds the 1.0 ms budget -> stops cleanly.
		assertFalse(budget.allowStreamingWork(1));
		assertEquals(2, budget.frameStreamingThrottled());
	}

	@Test
	void uncappedJitterTighteningIsStrictlyMonotonicAndSlowPcsScaleUp() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.VANILLA, 0);
		// Drive high jitter (> 0.8 ms MAD) with fast sub-ms frames: must stay at 1.0 ms floor, never inflate.
		long t = 10_000_000_000L;
		for (int i = 0; i < 20; i++) {
			budget.beginFrameWork(t);
			budget.endFrameWork(t + 300_000L);
			t += (i & 1) == 0 ? 300_000L : 5_000_000L;
		}
		assertTrue(budget.jitterMs() > 0.8);
		budget.beginFrameWork(t);
		budget.resolveStreamingDeadlineNs(4, true, 4_000_000L, t);
		assertEquals(1_000_000L, budget.frameStreamingBudgetNs(), "Jitter tightening must never inflate 1.0 ms floor");

		// Slow PC (16 ms frame work, calm jitter) scales ceiling up to 3.5 ms so streaming keeps up.
		FrameBudgetPacer slow = new FrameBudgetPacer();
		slow.setActiveOwner(FrameBudgetPacer.PacerOwner.VANILLA, 0);
		long ts = 20_000_000_000L;
		for (int i = 0; i < 8; i++) {
			slow.beginFrameWork(ts);
			slow.endFrameWork(ts + 16_000_000L);
			ts += 16_000_000L;
		}
		slow.beginFrameWork(ts);
		slow.resolveStreamingDeadlineNs(4, true, 4_000_000L, ts);
		assertEquals(3_500_000L, slow.frameStreamingBudgetNs());
	}

	@Test
	void priorityFloorDoesNotPileExtraItemsOntoAlreadyLateCappedFrame() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		long t0 = 9_000_000_000L;
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240);
		budget.beginFrameWork(t0);
		long deadline = budget.resolveStreamingDeadlineNs(4, true, 4_000_000L, t0 + 100_000L);

		// First item is allowed even after deadline so streaming can never starve...
		assertTrue(budget.allowStreamingWork(deadline + 50_000L, deadline, 4));
		budget.recordStreamingWork(200_000L);
		// ...but item #2 must stop immediately despite priorityFloor=4 once past hard deadline!
		assertFalse(budget.allowStreamingWork(deadline + 250_000L, deadline, 4));
	}

	@Test
	void latchedPresentTargetAndCadenceTimestampDriveAccurateStreamingDeadline() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		long t0 = 20_000_000_000L;
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240); // 4.166 ms period
		// Feed clean 4.166 ms cadence timestamps while deliberately staggering beginFrameWork (Stage 1 tick wake).
		for (int i = 0; i < 6; i++) {
			long cadence = t0 + i * 4_166_666L;
			long workStart = cadence + ((i & 1) == 0 ? 500_000L : 1_800_000L);
			budget.beginFrameWork(workStart);
			budget.observeCadenceTimestamp(cadence);
			budget.endFrameWork(workStart + 1_200_000L);
		}
		assertTrue(budget.jitterMs() < 0.05,
			"Deliberate Stage 1 tick-wake shifts must not inflate cadence jitter; got " + budget.jitterMs() + " ms");

		long frameStart = t0 + 6 * 4_166_666L + 1_500_000L;
		long targetPresent = t0 + 7 * 4_166_666L;
		budget.beginFrameWork(frameStart);
		budget.setLatchedPresentTargetNs(targetPresent);
		long deadline = budget.resolveStreamingDeadlineNs(4, true, 4_000_000L, frameStart + 200_000L);
		assertTrue(deadline < targetPresent,
			"Streaming deadline must lie strictly before latched targetPresent; got " + deadline + " vs " + targetPresent);
		assertTrue(budget.remainingStreamingHeadroomNs(deadline - 300_000L) >= 300_000L);
		assertEquals(0L, budget.remainingStreamingHeadroomNs(deadline + 1L));
	}

	@Test
	void cappedFrameDeadlineExpiresAndDenialStreaksStayDenied() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240);
		long now = System.nanoTime();
		budget.beginFrameWork(now);
		// Generous budget so the SPENT check never binds: every denial below must come from the
		// cached wall clock actually observing the latched deadline expire.
		long deadline = budget.resolveStreamingDeadlineNs(8, true, 4_000_000L, now);
		assertTrue(deadline < Long.MAX_VALUE, "capped frame must latch a hard deadline");

		// Admit a small batch with negligible recorded work (1 us each, far under both the
		// budget and the 250 us refresh quantum) so the loop ends well before expiry.
		int admitted = 0;
		while (admitted < 3 && budget.allowStreamingWork(1)) {
			budget.recordStreamingWork(1_000L);
			admitted++;
		}
		assertEquals(3, admitted, "fresh capped frame with free budget must admit the batch");
		assertTrue(budget.frameStreamingSpentNs() < budget.frameStreamingBudgetNs(),
			"spent must stay under budget so later denials are clock-driven");

		// Push the real wall clock well past the latched deadline, then confirm the cached clock
		// admits at most a bounded stale window (8 items since the last read) before denying for
		// the remainder of the frame — with spent still below budget, proving denials are
		// deadline-driven, not budget-driven.
		while (System.nanoTime() - now < 12_000_000L) {
			Thread.onSpinWait();
		}
		int staleAdmitted = 0;
		while (staleAdmitted < 64 && budget.allowStreamingWork(1)) {
			budget.recordStreamingWork(1_000L);
			staleAdmitted++;
		}
		assertTrue(staleAdmitted <= 8,
			"post-expiry stale admissions must be bounded by the cache quantum, got " + staleAdmitted);
		assertTrue(budget.frameStreamingSpentNs() < budget.frameStreamingBudgetNs(),
			"denials must be deadline-driven (spent stayed under budget)");
		for (int i = 0; i < 24; i++) {
			assertFalse(budget.allowStreamingWork(1), "expired deadline must deny (call " + i + ")");
			assertFalse(budget.hasSnapshotStreamingHeadroom(false), "expired deadline must deny headroom");
		}
		// Stage 2 re-entry: resolveStreamingDeadlineNs re-seeds the clock from the caller's fresh
		// timestamp, which is again past the deadline, so gates must stay denied.
		budget.resolveStreamingDeadlineNs(8, true, 4_000_000L, System.nanoTime());
		assertFalse(budget.allowStreamingWork(1), "post-reseed expired deadline must deny");
	}

	@Test
	void snapshotBudgetExhaustedLatchMatchesPriorityFloorsAndResetsNextFrame() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		budget.beginFrameWork(1_000_000L);
		budget.resolveStreamingDeadlineNs(2, true, 2_000_000L, 1_000_000L);
		// Spend >= 75% snapshot cap on 2 items (below nearPriorityFloor = 4).
		budget.recordStreamingWork(900_000L);
		budget.recordStreamingWork(900_000L);
		// Far floor (1) is denied, but near floor (4) is still open -> must NOT latch exhausted yet.
		assertFalse(budget.allowSnapshotStreamingWork(1, true));
		assertFalse(budget.isSnapshotBudgetExhausted(4, true));
		assertTrue(budget.allowSnapshotStreamingWork(4, true));
		budget.recordStreamingWork(100_000L);
		budget.recordStreamingWork(100_000L);
		// Now itemsDone == 4 >= nearFloor and spent >= cap -> exhausted latches true.
		assertFalse(budget.allowSnapshotStreamingWork(4, true));
		assertTrue(budget.isSnapshotBudgetExhausted(4, true));
		long before = budget.throttledUploadCount();
		budget.recordSnapshotThrottled();
		assertEquals(before + 1L, budget.throttledUploadCount());
		// Fresh frame resets exhausted state.
		budget.beginFrameWork(5_000_000L);
		budget.resolveStreamingDeadlineNs(2, true, 2_000_000L, 5_000_000L);
		assertFalse(budget.isSnapshotBudgetExhausted(4, true));
	}

	@Test
	void twoStageLatchedPresentTargetPreservesPacketAndStreamingHeadroom() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		long t0 = 30_000_000_000L;
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240); // 4.166 ms period
		for (int i = 0; i < 6; i++) {
			budget.beginFrameWork(t0 + i * 4_166_666L);
			budget.endFrameWork(t0 + i * 4_166_666L + 1_000_000L); // 1.0 ms work
		}
		// Stage 1 wakes 1.35 ms before targetPresent (standard two-stage wake window).
		long workStart = t0 + 6 * 4_166_666L;
		long targetPresent = workStart + 1_350_000L;
		budget.beginFrameWork(workStart);
		budget.setLatchedPresentTargetNs(targetPresent);

		long packetHeadroom = budget.remainingCappedPeriodHeadroomNs(workStart + 50_000L);
		assertTrue(packetHeadroom >= 900_000L,
			"Two-stage wake must not double-subtract ewmaWorkNs; got packetHeadroom=" + packetHeadroom);

		long streamStart = workStart + 650_000L; // 700 us before targetPresent (353 us above 347 us two-stage cushion)
		long deadline = budget.resolveStreamingDeadlineNs(4, true, 4_000_000L, streamStart);
		assertTrue(deadline > streamStart && deadline < targetPresent,
			"Streaming deadline must leave headroom instead of expiring on entry; start=" + streamStart
				+ " deadline=" + deadline + " target=" + targetPresent);
	}

	@Test
	void streamingInducedJitterDoesNotSelfThrottleAndBacklogWidensUncappedBudget() {
		// Frame work without streaming is rock-steady at 4.0 ms; alternating 0 ms / 3.0 ms streaming
		// bursts create > 1.0 ms total jitter, but non-streaming jitter stays ~0 ms.
		FrameBudgetPacer attributed = new FrameBudgetPacer();
		attributed.setActiveOwner(FrameBudgetPacer.PacerOwner.VANILLA, 0);
		long t = 50_000_000_000L;
		for (int i = 0; i < 20; i++) {
			attributed.beginFrameWork(t);
			long streamSpend = (i & 1) == 0 ? 0L : 3_000_000L;
			if (streamSpend > 0L) {
				attributed.recordStreamingWork(streamSpend);
			}
			attributed.endFrameWork(t + 4_000_000L + streamSpend);
			t += 4_000_000L + streamSpend;
		}
		assertTrue(attributed.jitterMs() > 0.8, "Total jitter reflects alternating streaming bursts");
		assertTrue(attributed.nonStreamingJitterMs() < 0.05,
			"Non-streaming jitter must stay near zero; got " + attributed.nonStreamingJitterMs() + " ms");

		// Baseline budget with zero backlog debt vs sustained throttling backlog debt
		FrameBudgetPacer calm = new FrameBudgetPacer();
		FrameBudgetPacer behind = new FrameBudgetPacer();
		calm.setActiveOwner(FrameBudgetPacer.PacerOwner.VANILLA, 0);
		behind.setActiveOwner(FrameBudgetPacer.PacerOwner.VANILLA, 0);
		long tc = 60_000_000_000L;
		for (int i = 0; i < 15; i++) {
			calm.beginFrameWork(tc);
			calm.endFrameWork(tc + 4_000_000L);

			behind.beginFrameWork(tc);
			behind.resolveStreamingDeadlineNs(8, true, 8_000_000L, tc);
			for (int k = 0; k < 64; k++) {
				behind.recordSnapshotThrottled();
			}
			behind.endFrameWork(tc + 4_000_000L);
			tc += 4_000_000L;
		}
		calm.beginFrameWork(tc);
		calm.resolveStreamingDeadlineNs(8, true, 8_000_000L, tc);
		behind.beginFrameWork(tc);
		behind.resolveStreamingDeadlineNs(8, true, 8_000_000L, tc);
		assertTrue(behind.backlogDebt() > 30.0);
		assertTrue(behind.frameStreamingBudgetNs() > calm.frameStreamingBudgetNs(),
			"Sustained backlog debt must widen uncapped streaming budget (" + behind.frameStreamingBudgetNs()
				+ " vs " + calm.frameStreamingBudgetNs() + ")");
	}

	@Test
	void twoStageCadenceSubtractsCurrentFrameStreamingSpend() {
		FrameBudgetPacer budget = new FrameBudgetPacer();
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 120);
		long t = 70_000_000_000L;
		// Establish steady 8.33 ms non-streaming baseline
		for (int i = 0; i < 10; i++) {
			budget.beginFrameWork(t);
			budget.observeCadenceTimestamp(t + 8_333_333L);
			budget.endFrameWork(t + 2_000_000L);
			t += 8_333_333L;
		}
		// Sudden 4.0 ms streaming burst on frame N that stretches present interval by +4.0 ms
		budget.beginFrameWork(t);
		budget.recordStreamingWork(4_000_000L);
		budget.observeCadenceTimestamp(t + 12_333_333L);
		budget.endFrameWork(t + 6_000_000L);
		assertTrue(budget.nonStreamingJitterMs() < 0.05,
			"Two-stage observeCadenceTimestamp must subtract frame N's streaming spend; got "
				+ budget.nonStreamingJitterMs() + " ms");
	}
}
