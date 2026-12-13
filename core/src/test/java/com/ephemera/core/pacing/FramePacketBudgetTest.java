package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class FramePacketBudgetTest {
	@Test
	void uncappedBudgetEscalatesByWallClockAgeAndTracksEscalationDrain() {
		FramePacketBudget budget = new FramePacketBudget();
		long t0 = 1_000_000_000L;

		assertEquals(FramePacketBudget.UNCAPPED_BASE_BUDGET_NS, budget.computeBudgetNs(0, 0L, t0));
		budget.observeDrainResult(true, t0);
		assertEquals(1L, budget.deferredFrames());
		assertEquals(0L, budget.backlogAgeNs(t0));

		// Still below 15 ms -> base budget
		assertEquals(FramePacketBudget.UNCAPPED_BASE_BUDGET_NS, budget.computeBudgetNs(0, 0L, t0 + 10_000_000L));
		// >= 15 ms -> 2x
		assertEquals(FramePacketBudget.UNCAPPED_BASE_BUDGET_NS * 2L, budget.computeBudgetNs(0, 0L, t0 + 15_000_000L));
		// >= 30 ms -> 4x
		assertEquals(FramePacketBudget.UNCAPPED_BASE_BUDGET_NS * 4L, budget.computeBudgetNs(0, 0L, t0 + 30_000_000L));
		// >= 40 ms -> unbounded catch-up drain
		assertEquals(Long.MAX_VALUE, budget.computeBudgetNs(0, 0L, t0 + 40_000_000L));

		// Recording escalation drain increments counter and resets backlog age immediately
		budget.recordEscalationDrain();
		assertEquals(1L, budget.escalationDrains());
		assertEquals(0L, budget.backlogAgeNs(t0 + 47_000_000L));
		assertEquals(FramePacketBudget.UNCAPPED_BASE_BUDGET_NS, budget.computeBudgetNs(0, 0L, t0 + 47_000_000L));
	}

	@Test
	void uncappedChunkBurstsScaleToActualCadenceAndStillCatchUp() {
		FramePacketBudget packets = new FramePacketBudget();
		FrameBudgetPacer frame = new FrameBudgetPacer();
		long t = 1_000_000_000L;
		frame.beginFrameWork(t);
		assertEquals(FramePacketBudget.UNCAPPED_BASE_BUDGET_NS, packets.computeBudgetNs(frame, t));
		t += 500_000L;
		frame.beginFrameWork(t);
		long slice = packets.computeBudgetNs(frame, t);
		assertTrue(slice > 0 && slice <= 500_000L, "Heavy queue must not claim several frames at once");
		packets.observeDrainResult(true, t);
		assertEquals(slice * 2, packets.computeBudgetNs(frame, t + FramePacketBudget.BACKLOG_STEP1_AGE_NS));
		assertEquals(Long.MAX_VALUE, packets.computeBudgetNs(frame, t + FramePacketBudget.BACKLOG_DRAIN_AGE_NS));
		packets.clearBacklog();
		frame.reset();
		frame.beginFrameWork(t);
		frame.beginFrameWork(t + 16_666_667L);
		assertEquals(FramePacketBudget.UNCAPPED_BASE_BUDGET_NS, packets.computeBudgetNs(frame, t + 16_666_667L));
	}

	@Test
	void cappedBudgetScalesWithRemainingHeadroomAndRespectsFloorAndCeiling() {
		FramePacketBudget budget = new FramePacketBudget();
		long t0 = 2_000_000_000L;

		// Tight headroom (500 us -> 45% = 225 us) clamps to 400 us floor
		assertEquals(FramePacketBudget.CAPPED_MIN_BUDGET_NS, budget.computeBudgetNs(240, 500_000L, t0));
		// Mid headroom (2.0 ms -> 45% = 900 us)
		assertEquals(900_000L, budget.computeBudgetNs(240, 2_000_000L, t0));
		// Wide headroom (10 ms -> 45% = 4.5 ms) clamps to 1.5 ms ceiling
		assertEquals(FramePacketBudget.CAPPED_MAX_BUDGET_NS, budget.computeBudgetNs(60, 10_000_000L, t0));
	}

	@Test
	void clearBacklogResetsEscalationState() {
		FramePacketBudget budget = new FramePacketBudget();
		long t0 = 5_000_000_000L;
		budget.observeDrainResult(true, t0);
		assertEquals(FramePacketBudget.UNCAPPED_BASE_BUDGET_NS * 2L, budget.computeBudgetNs(0, 0L, t0 + 20_000_000L));
		budget.clearBacklog();
		assertEquals(0L, budget.backlogAgeNs(t0 + 21_000_000L));
		assertEquals(FramePacketBudget.UNCAPPED_BASE_BUDGET_NS, budget.computeBudgetNs(0, 0L, t0 + 21_000_000L));
	}

	@Test
	void deadlineYieldsImmediatelyBeforeHeavyChunkPacketsButAllowsBoundedGameplayTail() {
		long deadline = 10_000_000L;

		// Before deadline: never yield regardless of packet type.
		assertFalse(FramePacketBudget.shouldYieldAtDeadline(true, 0, deadline - 1L, deadline));
		assertFalse(FramePacketBudget.shouldYieldAtDeadline(false, 100, deadline - 1L, deadline));

		// At/past deadline: heavy chunk/light packets yield immediately.
		assertTrue(FramePacketBudget.shouldYieldAtDeadline(true, 0, deadline, deadline));

		// At/past deadline: lightweight gameplay packets finish atomically within tail bounds.
		assertFalse(FramePacketBudget.shouldYieldAtDeadline(false, 0, deadline, deadline));
		assertFalse(FramePacketBudget.shouldYieldAtDeadline(
			false, FramePacketBudget.MAX_GAMEPLAY_TAIL_PACKETS - 1,
			deadline + FramePacketBudget.GAMEPLAY_TAIL_EXTRA_NS - 1L, deadline));

		// Tail bounds cap pathological non-chunk floods by either packet count or extra time.
		assertTrue(FramePacketBudget.shouldYieldAtDeadline(
			false, FramePacketBudget.MAX_GAMEPLAY_TAIL_PACKETS, deadline, deadline));
		assertTrue(FramePacketBudget.shouldYieldAtDeadline(
			false, 0, deadline + FramePacketBudget.GAMEPLAY_TAIL_EXTRA_NS, deadline));
	}
}
