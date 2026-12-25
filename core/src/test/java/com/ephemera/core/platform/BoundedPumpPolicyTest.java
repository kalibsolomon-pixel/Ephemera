package com.ephemera.core.platform;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class BoundedPumpPolicyTest {
	private record Msg(int id, long wParam, Runnable onDispatch) {}

	private static final class FakeOps implements BoundedPumpPolicy.Ops {
		final ArrayDeque<Msg> queue = new ArrayDeque<>();
		final List<Integer> dispatched = new ArrayList<>();
		final List<Long> repostedQuits = new ArrayList<>();
		boolean eligible = true;
		boolean stuckModifier;
		long nowNs = 1_000_000L;
		long peekCostNs = 1_000L;
		long dispatchCostNs = 1_000L;
		Runnable onEmptyPeek;
		Runnable onMoveDiscard;
		Msg last;

		void post(int id) {
			queue.addLast(new Msg(id, 0L, null));
		}

		void post(int id, long wParam, Runnable onDispatch) {
			queue.addLast(new Msg(id, wParam, onDispatch));
		}

		@Override public long nanoTime() { return nowNs; }
		@Override public boolean isEligible() { return eligible; }
		@Override public boolean hasStuckModifierKey() { return stuckModifier; }

		@Override
		public boolean peekRemove(int filterMin, int filterMax) {
			nowNs += peekCostNs;
			long uMin = Integer.toUnsignedLong(filterMin);
			long uMax = Integer.toUnsignedLong(filterMax);
			var it = queue.iterator();
			while (it.hasNext()) {
				Msg m = it.next();
				long uId = Integer.toUnsignedLong(m.id);
				// Mirror Win32 PeekMessageW: WM_QUIT is always retrieved regardless of filter.
				if (m.id == BoundedPumpPolicy.WM_QUIT || (uId >= uMin && uId <= uMax)) {
					it.remove();
					last = m;
					return true;
				}
			}
			if (onEmptyPeek != null) {
				Runnable hook = onEmptyPeek;
				onEmptyPeek = null;
				hook.run();
			}
			last = null;
			return false;
		}

		@Override public int lastMessage() { return last.id; }
		@Override public long lastWParam() { return last.wParam; }

		@Override
		public void dispatchLast() {
			nowNs += dispatchCostNs;
			dispatched.add(last.id);
			if (last.onDispatch != null) {
				last.onDispatch.run();
			}
		}

		@Override
		public void repostQuit(long exitCode) {
			repostedQuits.add(exitCode);
		}

		@Override
		public int discardPendingMouseMove() {
			nowNs += peekCostNs;
			if (onMoveDiscard != null) {
				Runnable hook = onMoveDiscard;
				onMoveDiscard = null;
				hook.run();
			}
			var it = queue.iterator();
			while (it.hasNext()) {
				Msg m = it.next();
				if (m.id == BoundedPumpPolicy.WM_QUIT) {
					it.remove();
					repostQuit(m.wParam);
					return BoundedPumpPolicy.DISCARD_WM_QUIT;
				}
				if (m.id == BoundedPumpPolicy.WM_MOUSEMOVE) {
					it.remove();
					return BoundedPumpPolicy.DISCARD_REMOVED;
				}
			}
			return BoundedPumpPolicy.DISCARD_NONE;
		}
	}

	@Test
	void drainsButtonsThenKeysAndWmNullThenHighRangeWhileSkippingMouseMove() {
		var policy = new BoundedPumpPolicy();
		var ops = new FakeOps();
		var metrics = new BoundedPumpPolicy.PollMetrics();

		ops.post(BoundedPumpPolicy.WM_MOUSEMOVE);
		ops.post(BoundedPumpPolicy.WM_NULL);
		ops.post(BoundedPumpPolicy.WM_KEYDOWN);
		ops.post(0x0401); // WM_USER + 1
		ops.post(0x0201); // WM_LBUTTONDOWN
		ops.post(BoundedPumpPolicy.WM_MOUSEMOVE);

		assertTrue(policy.poll(ops, metrics));
		assertFalse(metrics.handoffVanilla);
		assertFalse(metrics.budgetExhausted);
		assertEquals(List.of(0x0201, BoundedPumpPolicy.WM_NULL, BoundedPumpPolicy.WM_KEYDOWN, 0x0401), ops.dispatched);
		assertEquals(4, metrics.messagesDispatched);
		assertEquals(1, metrics.staleMovesRemoved);
		assertEquals(1, ops.queue.size(), "Only one stale WM_MOUSEMOVE should be removed per poll");
		assertEquals(BoundedPumpPolicy.WM_MOUSEMOVE, ops.queue.peekFirst().id);
	}

	@Test
	void repostsWmQuitInMainLoopAndDuringStaleMoveCleanup() {
		var policy = new BoundedPumpPolicy();
		var ops = new FakeOps();
		var metrics = new BoundedPumpPolicy.PollMetrics();

		ops.post(BoundedPumpPolicy.WM_QUIT, 42L, null);
		assertFalse(policy.poll(ops, metrics));
		assertTrue(metrics.handoffVanilla);
		assertEquals(BoundedPumpPolicy.HANDOFF_WM_QUIT, metrics.handoffReason);
		assertEquals(List.of(42L), ops.repostedQuits);
		assertTrue(ops.dispatched.isEmpty());

		// Inject WM_QUIT specifically when the final stale-move cleanup peek executes.
		var cleanupPolicy = new BoundedPumpPolicy();
		var cleanupOps = new FakeOps();
		cleanupOps.onMoveDiscard = () -> cleanupOps.post(BoundedPumpPolicy.WM_QUIT, 99L, null);
		assertFalse(cleanupPolicy.poll(cleanupOps, metrics));
		assertTrue(metrics.handoffVanilla);
		assertEquals(BoundedPumpPolicy.HANDOFF_WM_QUIT, metrics.handoffReason);
		assertEquals(List.of(99L), cleanupOps.repostedQuits, "WM_QUIT during stale-move cleanup must be reposted");
		assertEquals(0, metrics.staleMovesRemoved);
	}

	@Test
	void dispatchesLifecycleAndWmInputThenHandsOffToVanilla() {
		var policy = new BoundedPumpPolicy();
		var metrics = new BoundedPumpPolicy.PollMetrics();

		var focusOps = new FakeOps();
		focusOps.post(BoundedPumpPolicy.WM_KILLFOCUS);
		focusOps.post(BoundedPumpPolicy.WM_KEYDOWN);
		assertFalse(policy.poll(focusOps, metrics));
		assertEquals(BoundedPumpPolicy.HANDOFF_LIFECYCLE, metrics.handoffReason);
		assertEquals(List.of(BoundedPumpPolicy.WM_KILLFOCUS), focusOps.dispatched);
		assertEquals(1, focusOps.queue.size(), "Remaining messages left for vanilla glfwPollEvents");

		var rawOps = new FakeOps();
		rawOps.post(BoundedPumpPolicy.WM_INPUT);
		assertFalse(policy.poll(rawOps, metrics));
		assertEquals(BoundedPumpPolicy.HANDOFF_WM_INPUT, metrics.handoffReason);
		assertEquals(List.of(BoundedPumpPolicy.WM_INPUT), rawOps.dispatched);
	}

	@Test
	void handsOffImmediatelyOnStuckModifierOrMidPollEligibilityLoss() {
		var policy = new BoundedPumpPolicy();
		var metrics = new BoundedPumpPolicy.PollMetrics();

		var stuckOps = new FakeOps();
		stuckOps.stuckModifier = true;
		stuckOps.post(0x0201);
		assertFalse(policy.poll(stuckOps, metrics));
		assertEquals(BoundedPumpPolicy.HANDOFF_STUCK_MODIFIER, metrics.handoffReason);
		assertTrue(stuckOps.dispatched.isEmpty());

		var sentOps = new FakeOps();
		sentOps.onEmptyPeek = () -> sentOps.eligible = false;
		assertFalse(policy.poll(sentOps, metrics));
		assertEquals(BoundedPumpPolicy.HANDOFF_LOST_ELIGIBILITY, metrics.handoffReason);

		var escOps = new FakeOps();
		escOps.post(BoundedPumpPolicy.WM_KEYDOWN, 0x1BL, () -> escOps.eligible = false);
		escOps.post(BoundedPumpPolicy.WM_KEYUP);
		assertFalse(policy.poll(escOps, metrics));
		assertEquals(BoundedPumpPolicy.HANDOFF_LOST_ELIGIBILITY, metrics.handoffReason);
		assertEquals(List.of(BoundedPumpPolicy.WM_KEYDOWN), escOps.dispatched);
		assertEquals(1, escOps.queue.size());
	}

	@Test
	void preventsKeyboardStarvationWhenFirstPeekExceedsBudgetRepeatedly() {
		var policy = new BoundedPumpPolicy(300_000L, 64, 50_000_000L);
		var ops = new FakeOps();
		var metrics = new BoundedPumpPolicy.PollMetrics();

		// Empty button peek consumes 350 us (> 300 us budget) while WM_KEYUP waits in Range 1.
		ops.peekCostNs = 350_000L;
		ops.post(BoundedPumpPolicy.WM_KEYUP);

		// Poll 1: Range 0 empty peek exhausts budget -> rotates nextStartRange to Range 1.
		assertTrue(policy.poll(ops, metrics));
		assertTrue(metrics.budgetExhausted);
		assertTrue(ops.dispatched.isEmpty());

		// Poll 2: Starts directly on Range 1 and delivers WM_KEYUP immediately (never starved!).
		// Because Range 1 peek also exceeds 300 us, the 2nd consecutive budget exit hands off to vanilla.
		assertFalse(policy.poll(ops, metrics));
		assertTrue(metrics.budgetExhausted);
		assertEquals(BoundedPumpPolicy.HANDOFF_BUDGET_STARVATION, metrics.handoffReason);
		assertEquals(List.of(BoundedPumpPolicy.WM_KEYUP), ops.dispatched,
			"Pending WM_KEYUP must be delivered on the next poll instead of starving behind slow button peeks");
	}

	@Test
	void clearsPendingMouseMovesBeforeDispatchingControlKeyForAltGrSafety() {
		var policy = new BoundedPumpPolicy();
		var ops = new FakeOps();
		var metrics = new BoundedPumpPolicy.PollMetrics();

		boolean[] queueHadMoveDuringCtrlDispatch = {true};
		ops.post(BoundedPumpPolicy.WM_MOUSEMOVE);
		ops.post(BoundedPumpPolicy.WM_MOUSEMOVE);
		ops.post(BoundedPumpPolicy.WM_KEYDOWN, BoundedPumpPolicy.VK_CONTROL, () -> {
			queueHadMoveDuringCtrlDispatch[0] = ops.queue.stream()
				.anyMatch(m -> m.id == BoundedPumpPolicy.WM_MOUSEMOVE);
		});

		assertTrue(policy.poll(ops, metrics));
		assertFalse(queueHadMoveDuringCtrlDispatch[0],
			"Pending WM_MOUSEMOVE must be removed before dispatching VK_CONTROL so AltGr peek works");
		assertEquals(List.of(BoundedPumpPolicy.WM_KEYDOWN), ops.dispatched);
		assertEquals(2, metrics.staleMovesRemoved);

		// If WM_QUIT arrives during the VK_CONTROL move drain, VK_CONTROL is still dispatched and WM_QUIT is reposted.
		var quitOps = new FakeOps();
		quitOps.post(BoundedPumpPolicy.WM_KEYDOWN, BoundedPumpPolicy.VK_CONTROL, null);
		quitOps.onMoveDiscard = () -> quitOps.post(BoundedPumpPolicy.WM_QUIT, 55L, null);
		assertFalse(policy.poll(quitOps, metrics));
		assertEquals(BoundedPumpPolicy.HANDOFF_WM_QUIT, metrics.handoffReason);
		assertEquals(List.of(BoundedPumpPolicy.WM_KEYDOWN), quitOps.dispatched);
		assertEquals(List.of(55L), quitOps.repostedQuits);
	}

	@Test
	void enforcesMessageAndTimeBudgetsAndRateLimitsStaleMoveCleanup() {
		var policy = new BoundedPumpPolicy(100_000L, 4, 50_000_000L);
		var metrics = new BoundedPumpPolicy.PollMetrics();

		var capOps = new FakeOps();
		for (int i = 0; i < 6; i++) capOps.post(BoundedPumpPolicy.WM_KEYDOWN);
		assertTrue(policy.poll(capOps, metrics));
		assertTrue(metrics.budgetExhausted);
		assertEquals(4, metrics.messagesDispatched);
		assertEquals(2, capOps.queue.size());

		var timePolicy = new BoundedPumpPolicy(100_000L, 4, 50_000_000L);
		var timeOps = new FakeOps();
		timeOps.dispatchCostNs = 60_000L;
		timeOps.post(BoundedPumpPolicy.WM_KEYDOWN);
		timeOps.post(BoundedPumpPolicy.WM_KEYDOWN);
		timeOps.post(BoundedPumpPolicy.WM_KEYDOWN);
		assertTrue(timePolicy.poll(timeOps, metrics));
		assertTrue(metrics.budgetExhausted);
		assertEquals(2, metrics.messagesDispatched);

		var movePolicy = new BoundedPumpPolicy(300_000L, 64, 50_000_000L);
		var moveOps = new FakeOps();
		moveOps.post(BoundedPumpPolicy.WM_MOUSEMOVE);
		moveOps.post(BoundedPumpPolicy.WM_MOUSEMOVE);
		moveOps.post(BoundedPumpPolicy.WM_MOUSEMOVE);
		assertTrue(movePolicy.poll(moveOps, metrics));
		assertEquals(1, metrics.staleMovesRemoved, "First poll cleans up one stale move");
		moveOps.nowNs += 10_000_000L;
		assertTrue(movePolicy.poll(moveOps, metrics));
		assertEquals(0, metrics.staleMovesRemoved, "Within 50 ms without clicks, skips WM_MOUSEMOVE peek");
		moveOps.nowNs += 50_000_000L;
		assertTrue(movePolicy.poll(moveOps, metrics));
		assertEquals(1, metrics.staleMovesRemoved, "After 50 ms, removes one stale move");
	}
}
