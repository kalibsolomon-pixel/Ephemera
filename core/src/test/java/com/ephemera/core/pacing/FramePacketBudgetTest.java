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
		assertFalse(FramePacketBudget.shouldYieldAtDeadline(false, 256, deadline + FramePacketBudget.TICK_GAMEPLAY_TAIL_EXTRA_NS - 1L, deadline, true));
		assertTrue(FramePacketBudget.shouldYieldAtDeadline(false, FramePacketBudget.MAX_TICK_GAMEPLAY_TAIL_PACKETS, deadline, deadline, true));
		assertTrue(FramePacketBudget.shouldYieldAtDeadline(false, 0, deadline + FramePacketBudget.TICK_GAMEPLAY_TAIL_EXTRA_NS, deadline, true));
		assertTrue(FramePacketBudget.shouldYieldAtDeadline(true, 0, deadline, deadline, true));
		// Sustained 6 ms storm pushing meanFrameMs past 4 ms must keep slicing until backlog clears.
		for (int i = 0; i < 20; i++) frame.beginFrameWork(2_000_000_000L + i * 6_000_000L);
		assertFalse(FramePacketBudget.sliceTickBurst(frame, 1, false));
		assertTrue(FramePacketBudget.sliceTickBurst(frame, 1, true));
		// Capped play wakes early for ticks via Stage 1 and does not slice single-tick queues even with backlog.
		frame.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 240);
		assertFalse(FramePacketBudget.sliceTickBurst(frame, 1));
		assertFalse(FramePacketBudget.sliceTickBurst(frame, 1, true));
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
		// >= 15 ms -> 2x (5 ms, below 6 ms ceiling)
		assertEquals(FramePacketBudget.UNCAPPED_BASE_BUDGET_NS * 2L, budget.computeBudgetNs(0, 0L, t0 + 15_000_000L));
		// >= 30 ms -> 4x clamped strictly to 6 ms MAX_BUDGETED_SLICE_NS
		assertEquals(FramePacketBudget.MAX_BUDGETED_SLICE_NS, budget.computeBudgetNs(0, 0L, t0 + 30_000_000L));
		// >= 40 ms -> bounded 6 ms catch-up slice (no sudden unbounded cliff under steady streaming)
		assertEquals(FramePacketBudget.MAX_BUDGETED_SLICE_NS,
			budget.computeBudgetNs(0, 0L, t0 + FramePacketBudget.BACKLOG_CATCHUP_AGE_NS));
		// Just below 120 ms -> still strictly bounded to 6 ms
		assertEquals(FramePacketBudget.MAX_BUDGETED_SLICE_NS,
			budget.computeBudgetNs(0, 0L, t0 + FramePacketBudget.BACKLOG_DRAIN_AGE_NS - 1L));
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

		// Sustained 50 ms streaming between ticks must stay strictly clamped at 6 ms (never 10 ms or 16 ms).
		packets.observeDrainResult(true, now);
		for (long ageMs : new long[]{0L, 15L, 30L, 40L, 50L, 119L}) {
			long normalSlice = packets.computeBudgetNs(frame, now + ageMs * 1_000_000L);
			long tickSlice = packets.computeTickBudgetNs(frame, now + ageMs * 1_000_000L);
			assertTrue(normalSlice > 0L && normalSlice <= FramePacketBudget.MAX_BUDGETED_SLICE_NS,
				"normal slice exceeded 6 ms at age=" + ageMs + " ms: " + normalSlice);
			assertTrue(tickSlice >= FramePacketBudget.TICK_BURST_BUDGET_NS && tickSlice <= FramePacketBudget.MAX_BUDGETED_SLICE_NS,
				"tick slice exceeded 6 ms at age=" + ageMs + " ms: " + tickSlice);
		}
		assertEquals(Long.MAX_VALUE, packets.computeTickBudgetNs(frame, now + FramePacketBudget.BACKLOG_DRAIN_AGE_NS));
	}

	@Test
	void multiHeavyPacketTickQueueYieldsBeforeSecondChunkAndNeverExceedsSixMs() {
		FramePacketBudget packets = new FramePacketBudget();
		FrameBudgetPacer frame = new FrameBudgetPacer();
		frame.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, 0);
		long t = 1_000_000_000L;
		for (int i = 0; i < 20; i++) {
			frame.beginFrameWork(t + i * 500_000L);
		}
		long now = t + 20 * 500_000L;
		assertTrue(FramePacketBudget.sliceTickBurst(frame, 1));
		long tickBudget = packets.computeTickBudgetNs(frame, now);
		assertEquals(FramePacketBudget.TICK_BURST_BUDGET_NS, tickBudget);

		record SimPacket(String name, boolean heavy, long costNs) {}
		ArrayDeque<SimPacket> queue = new ArrayDeque<>(List.of(
			new SimPacket("chunk1", true, 2_500_000L),
			new SimPacket("chunk2", true, 2_500_000L),
			new SimPacket("chunk3", true, 2_500_000L),
			new SimPacket("move1", false, 50_000L)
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
		// chunk1 (2.5 ms) + chunk2 (5.0 ms >= 4 ms deadline) finish, then chunk3 yields cleanly before blowing the frame.
		assertEquals(List.of("chunk1", "chunk2"), handled);
		assertEquals("chunk3", queue.peek().name());
	}

	@Test
	void cumulativeSixMsHardDeadlineCapsEscalatedTickAndNonTickSlices() {
		long start = 10_000_000_000L;
		long hard = start + FramePacketBudget.MAX_BUDGETED_SLICE_NS; // +6 ms

		// Base 4 ms tick slice: allows 2 ms gameplay tail up to the 6 ms cumulative ceiling.
		long d4 = start + 4_000_000L;
		assertFalse(FramePacketBudget.shouldYieldAtDeadline(false, 10, d4 + 1_999_999L, d4, hard, true));
		assertTrue(FramePacketBudget.shouldYieldAtDeadline(false, 10, hard, d4, hard, true));

		// Backlog-escalated 5 ms tick slice: tail shrinks to 1 ms so total never exceeds 6 ms.
		long d5 = start + 5_000_000L;
		assertFalse(FramePacketBudget.shouldYieldAtDeadline(false, 10, d5 + 999_999L, d5, hard, true));
		assertTrue(FramePacketBudget.shouldYieldAtDeadline(false, 10, hard, d5, hard, true));

		// Max-escalated 6 ms tick slice: yields immediately at 6 ms (zero 6+4=10 ms overshoot).
		long d6 = start + 6_000_000L;
		assertTrue(FramePacketBudget.shouldYieldAtDeadline(false, 0, d6, d6, hard, true));
		assertTrue(FramePacketBudget.shouldYieldAtDeadline(false, 0, d6, d6, hard, false));
	}
}
