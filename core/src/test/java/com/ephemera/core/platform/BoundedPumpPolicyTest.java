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
				if (uId >= uMin && uId <= uMax) {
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
	}

	@Test
	void drainsButtonsThenKeysThenHighRangeWhileSkippingMouseMove() {
		var policy = new BoundedPumpPolicy();
		var ops = new FakeOps();
		var metrics = new BoundedPumpPolicy.PollMetrics();

		ops.post(BoundedPumpPolicy.WM_MOUSEMOVE);
		ops.post(0x0100); // WM_KEYDOWN
		ops.post(0x0401); // WM_USER + 1
		ops.post(0x0201); // WM_LBUTTONDOWN
		ops.post(BoundedPumpPolicy.WM_MOUSEMOVE);

		assertTrue(policy.poll(ops, metrics));
		assertFalse(metrics.handoffVanilla);
		assertFalse(metrics.budgetExhausted);
		assertEquals(List.of(0x0201, 0x0100, 0x0401), ops.dispatched);
		assertEquals(3, metrics.messagesDispatched);
		// Button message triggers removal of at most ONE stale WM_MOUSEMOVE without dispatching it.
		assertEquals(1, metrics.staleMovesRemoved);
		assertEquals(1, ops.queue.size(), "Only one stale WM_MOUSEMOVE should be removed per poll");
		assertEquals(BoundedPumpPolicy.WM_MOUSEMOVE, ops.queue.peekFirst().id);
	}

	@Test
	void repostsWmQuitAndHandsOffToVanilla() {
		var policy = new BoundedPumpPolicy();
		var ops = new FakeOps();
		var metrics = new BoundedPumpPolicy.PollMetrics();

		ops.post(BoundedPumpPolicy.WM_QUIT, 42L, null);
		assertFalse(policy.poll(ops, metrics));
		assertTrue(metrics.handoffVanilla);
		assertEquals(BoundedPumpPolicy.HANDOFF_WM_QUIT, metrics.handoffReason);
		assertEquals(List.of(42L), ops.repostedQuits);
		assertTrue(ops.dispatched.isEmpty());
	}

	@Test
	void dispatchesLifecycleAndWmInputThenHandsOffToVanilla() {
		var policy = new BoundedPumpPolicy();
		var metrics = new BoundedPumpPolicy.PollMetrics();

		var focusOps = new FakeOps();
		focusOps.post(BoundedPumpPolicy.WM_KILLFOCUS);
		focusOps.post(0x0100);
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

		// Eligibility lost via synchronous sent message during an empty PeekMessage.
		var sentOps = new FakeOps();
		sentOps.onEmptyPeek = () -> sentOps.eligible = false;
		assertFalse(policy.poll(sentOps, metrics));
		assertEquals(BoundedPumpPolicy.HANDOFF_LOST_ELIGIBILITY, metrics.handoffReason);

		// Eligibility lost via callback during dispatch (e.g. pressing Esc opens PauseScreen).
		var escOps = new FakeOps();
		escOps.post(0x0100, 0x1BL, () -> escOps.eligible = false);
		escOps.post(0x0101);
		assertFalse(policy.poll(escOps, metrics));
		assertEquals(BoundedPumpPolicy.HANDOFF_LOST_ELIGIBILITY, metrics.handoffReason);
		assertEquals(List.of(0x0100), escOps.dispatched);
		assertEquals(1, escOps.queue.size());
	}

	@Test
	void enforcesMessageAndTimeBudgetsAndRateLimitsStaleMoveCleanup() {
		var policy = new BoundedPumpPolicy(100_000L, 4, 50_000_000L);
		var metrics = new BoundedPumpPolicy.PollMetrics();

		// Message cap
		var capOps = new FakeOps();
		for (int i = 0; i < 6; i++) capOps.post(0x0100);
		assertTrue(policy.poll(capOps, metrics));
		assertTrue(metrics.budgetExhausted);
		assertEquals(4, metrics.messagesDispatched);
		assertEquals(2, capOps.queue.size());

		// Time cap
		var timeOps = new FakeOps();
		timeOps.dispatchCostNs = 60_000L;
		timeOps.post(0x0100);
		timeOps.post(0x0100);
		timeOps.post(0x0100);
		assertTrue(policy.poll(timeOps, metrics));
		assertTrue(metrics.budgetExhausted);
		assertEquals(2, metrics.messagesDispatched);

		// 50 ms stale-move cleanup interval
		var movePolicy = new BoundedPumpPolicy(300_000L, 64, 50_000_000L);
		var moveOps = new FakeOps();
		moveOps.post(BoundedPumpPolicy.WM_MOUSEMOVE);
		moveOps.post(BoundedPumpPolicy.WM_MOUSEMOVE);
		moveOps.post(BoundedPumpPolicy.WM_MOUSEMOVE);
		assertTrue(movePolicy.poll(moveOps, metrics));
		assertEquals(1, metrics.staleMovesRemoved, "First poll cleans up one stale move");
		moveOps.nowNs += 10_000_000L; // +10 ms (< 50 ms)
		assertTrue(movePolicy.poll(moveOps, metrics));
		assertEquals(0, metrics.staleMovesRemoved, "Within 50 ms without clicks, skips WM_MOUSEMOVE peek");
		moveOps.nowNs += 50_000_000L; // +50 ms
		assertTrue(movePolicy.poll(moveOps, metrics));
		assertEquals(1, metrics.staleMovesRemoved, "After 50 ms, removes one stale move");
	}
}
