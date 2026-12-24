package com.ephemera.core.pacing;

import java.util.ArrayDeque;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class FramePacketBudgetTest {
	@Test
	void fastUncappedTickYieldsAtChunkBoundariesButFinishesGameplayPackets() {
		var frame = new FrameBudgetPacer();
		frame.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 0);
		assertFalse(FramePacketBudget.sliceTickBurst(frame, 1));
		for (int i = 0; i < 20; i++) frame.beginFrameWork(1_000_000_000L + i * 1_550_000L);
		assertTrue(FramePacketBudget.sliceTickBurst(frame, 1));
		assertFalse(FramePacketBudget.sliceTickBurst(frame, 2));
		long deadline = 1_000_000_000L;
		assertFalse(FramePacketBudget.shouldYieldAtDeadline(false, 70, deadline + 2_000_000, deadline, true));
		assertTrue(FramePacketBudget.shouldYieldAtDeadline(true, 0, deadline, deadline, true));
		frame.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240);
		assertFalse(FramePacketBudget.sliceTickBurst(frame, 1));
	}

	@Test
	void expensiveFirstTaskUsesTheFrameSliceEvenWhenThereWereNoPackets() {
		var budget = new FramePacketBudget();
		var frame = new FrameBudgetPacer();
		long[] now = {1_000_000_000L};
		frame.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240);
		frame.beginFrameWork(now[0]);
		assertTrue(budget.computeBudgetNs(frame, now[0]) < 2_000_000L);
		var tasks = new ArrayDeque<>(List.of(2_000_000L, 1_000_000L));
		assertFalse(budget.drainTasks(frame, Long.MAX_VALUE, tasks, () -> {
			if (tasks.isEmpty()) return false;
			now[0] += tasks.remove();
			return true;
		}, () -> true, () -> now[0]));
		assertEquals(1, tasks.size());
		assertEquals(1, budget.deferredFrames());
	}

	@Test
	void taskAfterTheSharedPacketDeadlineWaitsUntilTheNextFrame() {
		var budget = new FramePacketBudget();
		long[] now = {1_000_000_000L};
		var tasks = new ArrayDeque<>(List.of(100_000L, 300_000L, 1_000_000L));
		assertFalse(budget.drainTasks(new FrameBudgetPacer(), now[0] + 400_000, tasks, () -> {
			if (tasks.isEmpty()) return false;
			now[0] += tasks.remove();
			return true;
		}, () -> true, () -> now[0]));
		assertEquals(1, tasks.size());
		assertEquals(1_000_000L, tasks.peek());
	}

	@Test
	void idleFramesStillPollForDelayedCrashesWithoutReadingTheClock() {
		var budget = new FramePacketBudget();
		budget.observeDrainResult(true, 100L);
		int[] polls = {0};
		assertFalse(budget.drainTasks(new FrameBudgetPacer(), Long.MAX_VALUE, new ArrayDeque<>(), () -> {
			polls[0]++;
			return false;
		}, () -> fail("No task ran"), () -> fail("Idle clock read")));
		assertEquals(1, polls[0]);
		assertEquals(0, budget.backlogAgeNs(200L));
	}

	@Test
	void expiredPacketDeadlineStillAllowsOneTaskPerFrame() {
		var budget = new FramePacketBudget();
		var tasks = new ArrayDeque<>(List.of(1, 2));
		for (long deadline : new long[]{100L, 200L}) {
			assertFalse(budget.drainTasks(new FrameBudgetPacer(), deadline, tasks,
				() -> tasks.poll() != null, () -> true, () -> deadline + 1));
			if (deadline == 100L) assertEquals(2, tasks.peek());
		}
		assertTrue(tasks.isEmpty());
		assertEquals(1, budget.deferredFrames());
		assertEquals(0, budget.backlogAgeNs(300L));
	}

	@Test
	void pauseDuringTaskHandsRemainingQueueBackToVanilla() {
		var budget = new FramePacketBudget();
		budget.observeDrainResult(true, 100L);
		var tasks = new ArrayDeque<>(List.of(1, 2));
		assertTrue(budget.drainTasks(new FrameBudgetPacer(), Long.MAX_VALUE, tasks,
			() -> tasks.poll() != null, () -> false, () -> 200L));
		assertEquals(2, tasks.peek());
		assertEquals(0, budget.backlogAgeNs(300L));
	}

	@Test
	void standaloneBacklogEscalatesBeforeTheFirstTask() {
		var budget = new FramePacketBudget();
		budget.observeDrainResult(true, 100L);
		var tasks = new ArrayDeque<>(List.of(1, 2));
		assertTrue(budget.drainTasks(new FrameBudgetPacer(), Long.MAX_VALUE, tasks,
			() -> fail("Vanilla handles all tasks"), () -> true, () -> 100L + FramePacketBudget.BACKLOG_DRAIN_AGE_NS));
		assertEquals(1, budget.escalationDrains());
		assertEquals(0, budget.backlogAgeNs(100_000_000L));
	}

	@Test
	void concurrentArrivalAfterEmptyCheckCannotStartAnUntimedBurst() {
		var budget = new FramePacketBudget();
		var tasks = new ArrayDeque<Integer>();
		assertFalse(budget.drainTasks(new FrameBudgetPacer(), Long.MAX_VALUE, tasks, () -> {
			if (tasks.isEmpty()) tasks.addAll(List.of(1, 2));
			assertEquals(1, tasks.remove());
			return true;
		}, () -> true, () -> 200L));
		assertEquals(2, tasks.peek());
		assertEquals(1, budget.deferredFrames());
	}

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
		// >= 40 ms -> bounded catch-up slice (no sudden unbounded cliff under steady streaming)
		assertEquals(
			Math.max(FramePacketBudget.UNCAPPED_BASE_BUDGET_NS * 4L, FramePacketBudget.BACKLOG_CATCHUP_BUDGET_NS),
			budget.computeBudgetNs(0, 0L, t0 + FramePacketBudget.BACKLOG_CATCHUP_AGE_NS));
		// >= 120 ms -> hard anti-starvation unbounded catch-up drain
		assertEquals(Long.MAX_VALUE, budget.computeBudgetNs(0, 0L, t0 + FramePacketBudget.BACKLOG_DRAIN_AGE_NS));

		// Recording escalation drain increments counter and resets backlog age immediately
		budget.recordEscalationDrain();
		assertEquals(1L, budget.escalationDrains());
		assertEquals(0L, budget.backlogAgeNs(t0 + FramePacketBudget.BACKLOG_DRAIN_AGE_NS + 7_000_000L));
		assertEquals(FramePacketBudget.UNCAPPED_BASE_BUDGET_NS,
			budget.computeBudgetNs(0, 0L, t0 + FramePacketBudget.BACKLOG_DRAIN_AGE_NS + 7_000_000L));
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

	@Test
	void tickFrameBudgetPreventsChunkPacketFromDelayingQueuedCombatMovementUpdates() {
		FramePacketBudget packets = new FramePacketBudget();
		FrameBudgetPacer frame = new FrameBudgetPacer();
		frame.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 0);
		long t = 1_000_000_000L;
		for (int i = 0; i < 20; i++) {
			frame.beginFrameWork(t + i * 500_000L);
		}
		long now = t + 20 * 500_000L;

		// Non-tick uncapped frame stays tight (~0.4-0.5 ms); tick frame grants at least 4 ms.
		long nonTickBudget = packets.computeBudgetNs(frame, now);
		long tickBudget = packets.computeTickBudgetNs(frame, now);
		assertTrue(nonTickBudget <= 500_000L, "non-tick budget should track fast frame time: " + nonTickBudget);
		assertTrue(tickBudget >= FramePacketBudget.TICK_BURST_BUDGET_NS, "tick budget must cover mixed chunk+combat queue");

		// Simulate FIFO queue on a tick frame: [heavy chunk (1.2 ms), move1 (0.05 ms), move2 (0.05 ms), hit (0.05 ms)].
		// All four must execute in strict FIFO order within the tick frame without missing the tick.
		record SimPacket(String name, boolean heavy, long costNs) {}
		ArrayDeque<SimPacket> queue = new ArrayDeque<>(List.of(
			new SimPacket("chunk1", true, 1_200_000L),
			new SimPacket("move1", false, 50_000L),
			new SimPacket("move2", false, 50_000L),
			new SimPacket("attack", false, 50_000L)
		));
		List<String> handled = new java.util.ArrayList<>();
		long deadline = now + tickBudget;
		long clock = now;
		int tail = 0;
		while (!queue.isEmpty()) {
			SimPacket p = queue.poll();
			handled.add(p.name());
			clock += p.costNs();
			if (!queue.isEmpty() && clock >= deadline) {
				SimPacket next = queue.peek();
				if (FramePacketBudget.shouldYieldAtDeadline(next.heavy(), tail, clock, deadline, true)) {
					break;
				}
				tail++;
			}
		}
		assertEquals(List.of("chunk1", "move1", "move2", "attack"), handled, "FIFO order preserved and zero combat packets missed tick");
		assertTrue(queue.isEmpty());

		// Sustained 50 ms streaming between ticks must use bounded catch-up, not unbounded Long.MAX_VALUE.
		packets.observeDrainResult(true, now);
		long catchup = packets.computeBudgetNs(frame, now + 50_000_000L);
		assertNotEquals(Long.MAX_VALUE, catchup, "steady 50 ms streaming must not trigger unbounded drain cliff");
		assertTrue(catchup >= FramePacketBudget.BACKLOG_CATCHUP_BUDGET_NS && catchup <= 10_000_000L);
	}
}
