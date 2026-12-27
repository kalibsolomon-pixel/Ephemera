package com.ephemera.core.platform;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class BoundedPumpPolicyTest {
	private record Msg(int id, long wParam, int timeMs, Runnable onDispatch) {}

	private static final class FakeOps implements BoundedPumpPolicy.Ops {
		final ArrayDeque<Msg> queue = new ArrayDeque<>();
		final List<Integer> dispatched = new ArrayList<>();
		final List<Long> repostedQuits = new ArrayList<>();
		boolean eligible = true;
		boolean stuckModifier;
		long nowNs = 1_000_000L;
		long peekCostNs = 1_000L;
		long dispatchCostNs = 1_000L;
		int nextTimeMs = 100;
		/** Models Win32 thread-local GetMessageTime(), updated ONLY on PM_REMOVE retrievals. */
		int threadMessageTimeMs = -1;
		Runnable onEmptyPeek;
		Runnable onMoveDiscard;
		Msg last;

		void post(int id) {
			queue.addLast(new Msg(id, 0L, nextTimeMs++, null));
		}

		void post(int id, long wParam, Runnable onDispatch) {
			queue.addLast(new Msg(id, wParam, nextTimeMs++, onDispatch));
		}

		void postAtTime(int id, long wParam, int timeMs, Runnable onDispatch) {
			queue.addLast(new Msg(id, wParam, timeMs, onDispatch));
		}

		@Override public long nanoTime() { return nowNs; }
		@Override public boolean isEligible() { return eligible; }
		@Override public boolean hasStuckModifierKey() { return stuckModifier; }

		@Override
		public boolean peekNoRemove(int filterMin, int filterMax) {
			nowNs += peekCostNs;
			long uMin = Integer.toUnsignedLong(filterMin);
			long uMax = Integer.toUnsignedLong(filterMax);
			for (Msg m : queue) {
				long uId = Integer.toUnsignedLong(m.id);
				if (m.id == BoundedPumpPolicy.WM_QUIT || (uId >= uMin && uId <= uMax)) {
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

		@Override
		public boolean peekRemove(int filterMin, int filterMax) {
			nowNs += peekCostNs;
			long uMin = Integer.toUnsignedLong(filterMin);
			long uMax = Integer.toUnsignedLong(filterMax);
			var it = queue.iterator();
			while (it.hasNext()) {
				Msg m = it.next();
				long uId = Integer.toUnsignedLong(m.id);
				// A zero pair selects all messages. WM_QUIT ignores even a nonzero filter.
				if ((filterMin == 0 && filterMax == 0) || m.id == BoundedPumpPolicy.WM_QUIT || (uId >= uMin && uId <= uMax)) {
					it.remove();
					last = m;
					threadMessageTimeMs = m.timeMs;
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
					threadMessageTimeMs = m.timeMs;
					repostQuit(m.wParam);
					return BoundedPumpPolicy.DISCARD_WM_QUIT;
				}
				if (m.id == BoundedPumpPolicy.WM_MOUSEMOVE) {
					it.remove();
					threadMessageTimeMs = m.timeMs;
					return BoundedPumpPolicy.DISCARD_REMOVED;
				}
			}
			return BoundedPumpPolicy.DISCARD_NONE;
		}
	}

	@Test
	void firstFloodIsBoundedAndNoClickOrKeyIsDropped() {
		var p = new BoundedPumpPolicy();
		var ops = new FakeOps();
		var m = new BoundedPumpPolicy.PollMetrics();
		var expected = new ArrayList<Integer>();
		for (int i = 0; i < 200; i++) {
			int msg = i % 10 == 0 ? 0x101 : i % 3 == 0 ? 0x201 : 0x200;
			ops.post(msg);
			expected.add(msg);
		}
		assertTrue(p.pollOrdered(ops, m));
		assertEquals(64, m.messagesDispatched);
		assertTrue(m.budgetExhausted);
		assertEquals(136, ops.queue.size());
		for (int i = 0; i < 3; i++) assertTrue(p.pollOrdered(ops, m));
		assertEquals(expected, ops.dispatched);
		assertFalse(m.budgetExhausted);
	}

	@Test
	void orderedPollPreservesMovesAltGrAndClicksAcrossBudgetExits() {
		var p = new BoundedPumpPolicy(500_000L, 2, 1L);
		var ops = new FakeOps();
		var m = new BoundedPumpPolicy.PollMetrics();
		ops.post(0x200);
		ops.postAtTime(0x100, 0x11, 120, () -> {
			assertEquals(120, ops.threadMessageTimeMs);
			assertEquals(0x104, ops.queue.getFirst().id);
		});
		ops.postAtTime(0x104, 0x12, 120, null);
		ops.post(0x201);
		ops.post(0x101);
		assertTrue(p.pollOrdered(ops, m));
		assertTrue(m.budgetExhausted);
		assertEquals(List.of(0x200, 0x100), ops.dispatched);
		ops.nowNs += 300_000_000L;
		assertTrue(p.pollOrdered(ops, m));
		assertTrue(m.budgetExhausted);
		assertTrue(p.pollOrdered(ops, m));
		assertFalse(m.budgetExhausted);
		assertEquals(List.of(0x200, 0x100, 0x104, 0x201, 0x101), ops.dispatched);
	}

	@Test
	void orderedPollCannotSwallowQuitRawInputOrFocusChanges() {
		var p = new BoundedPumpPolicy();
		var m = new BoundedPumpPolicy.PollMetrics();
		for (int id : new int[] { 0x12, 0xFF, 0x08, 0x100 }) {
			var ops = new FakeOps();
			ops.post(id, 42L, () -> ops.eligible = false);
			ops.post(0x201);
			assertFalse(p.pollOrdered(ops, m));
			assertTrue(m.handoffVanilla);
			assertEquals(1, ops.queue.size());
			if (id == 0x12) {
				assertEquals(List.of(42L), ops.repostedQuits);
				assertTrue(ops.dispatched.isEmpty());
			} else assertEquals(List.of(id), ops.dispatched);
		}
		var ops = new FakeOps();
		ops.onEmptyPeek = () -> ops.eligible = false;
		assertFalse(p.pollOrdered(ops, m));
		ops.post(0x201);
		assertFalse(p.pollOrdered(ops, m));
		ops.eligible = true;
		ops.stuckModifier = true;
		assertFalse(p.pollOrdered(ops, m));
		assertTrue(ops.dispatched.isEmpty());
	}

	@Test
	void slowPeekStillDeliversRemovedMessageAndLeavesTailQueued() {
		var p = new BoundedPumpPolicy();
		var ops = new FakeOps();
		var m = new BoundedPumpPolicy.PollMetrics();
		ops.post(0x200);
		ops.post(0x101);
		ops.peekCostNs = 10_000_000L;
		assertTrue(p.pollOrdered(ops, m));
		assertEquals(10_000_000L, m.maxPeekNs);
		assertEquals(0x200, m.slowestMessage);
		assertEquals(1, m.messagesDispatched);
		assertTrue(m.budgetExhausted);
		assertEquals(1, ops.queue.size());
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
	void preventsKeyboardStarvationWithoutHandingOffBurstToVanilla() {
		var policy = new BoundedPumpPolicy(300_000L, 64, 50_000_000L, 250_000_000L);
		var ops = new FakeOps();
		var metrics = new BoundedPumpPolicy.PollMetrics();

		// Empty button peek consumes 350 us (> 300 us budget) while WM_KEYUP waits in Range 1
		// and a high-range message waits in Range 2.
		ops.peekCostNs = 350_000L;
		ops.post(BoundedPumpPolicy.WM_KEYUP);
		ops.post(0x0401);

		// Poll 1: Range 0 empty peek exhausts budget -> rotates nextStartRange to Range 1 (NO vanilla handoff).
		assertTrue(policy.poll(ops, metrics));
		assertTrue(metrics.budgetExhausted);
		assertFalse(metrics.handoffVanilla);
		assertTrue(ops.dispatched.isEmpty());

		// Poll 2: Starts directly on Range 1 and delivers WM_KEYUP, still staying bounded (no 2-exit cascade!).
		assertTrue(policy.poll(ops, metrics));
		assertTrue(metrics.budgetExhausted);
		assertFalse(metrics.handoffVanilla);
		assertEquals(List.of(BoundedPumpPolicy.WM_KEYUP), ops.dispatched,
			"Pending WM_KEYUP must be delivered on the next poll instead of starving behind slow button peeks");

		// Poll 3: Rotates to Range 2 and delivers high-range message while still staying bounded.
		assertTrue(policy.poll(ops, metrics));
		assertTrue(metrics.budgetExhausted);
		assertFalse(metrics.handoffVanilla);
		assertEquals(List.of(BoundedPumpPolicy.WM_KEYUP, 0x0401), ops.dispatched,
			"High-range messages must receive a first peek within three polls");
	}

	@Test
	void rotatesAllThreeRangesUnderContinuousFloodAndEscapesOnlyAfterSustainedWallClockStarvation() {
		// 5 ms starvation escape window for deterministic test speed.
		var policy = new BoundedPumpPolicy(300_000L, 64, 50_000_000L, 5_000_000L);
		var ops = new FakeOps();
		var metrics = new BoundedPumpPolicy.PollMetrics();
		ops.peekCostNs = 350_000L;

		// Continuous button flood with interleaved key-up and high-range messages: stays bounded across
		// many consecutive slow polls while delivering all three ranges fairly until 5 ms unbroken starvation.
		for (int i = 0; i < 6; i++) {
			ops.post(0x0201); // WM_LBUTTONDOWN
		}
		ops.post(BoundedPumpPolicy.WM_KEYUP);
		ops.post(0x0402);

		boolean sawKeyUp = false;
		boolean sawHigh = false;
		boolean handedOff = false;
		int polls = 0;
		for (; polls < 30; polls++) {
			boolean stayedBounded = policy.poll(ops, metrics);
			if (ops.dispatched.contains(BoundedPumpPolicy.WM_KEYUP)) sawKeyUp = true;
			if (ops.dispatched.contains(0x0402)) sawHigh = true;
			if (!stayedBounded) {
				handedOff = true;
				assertEquals(BoundedPumpPolicy.HANDOFF_BUDGET_STARVATION, metrics.handoffReason);
				break;
			}
			assertTrue(metrics.budgetExhausted);
			assertFalse(metrics.handoffVanilla);
			ops.post(0x0201); // keep button range flooded
		}
		assertTrue(sawKeyUp, "WM_KEYUP must be delivered within three polls even under continuous button flood");
		assertTrue(sawHigh, "High-range message must be delivered within three polls even under continuous button flood");
		assertTrue(polls >= 10, "Brief burst (< 5 ms) must stay bounded instead of cascading after 2 exits");
		assertTrue(handedOff, "Unbroken budget exhaustion past maxStarvationNs must eventually hand off");

		// Clean sweep resets starvation window so a later brief burst stays bounded again.
		ops.queue.clear();
		ops.peekCostNs = 1_000L;
		assertTrue(policy.poll(ops, metrics));
		assertFalse(metrics.budgetExhausted);
		ops.peekCostNs = 350_000L;
		assertTrue(policy.poll(ops, metrics));
		assertTrue(policy.poll(ops, metrics));
		assertTrue(policy.poll(ops, metrics));
	}

	@Test
	void clearsPendingMouseMovesBeforeRemovingControlKeySoGetMessageTimeMatchesAltGr() {
		var policy = new BoundedPumpPolicy();
		var ops = new FakeOps();
		var metrics = new BoundedPumpPolicy.PollMetrics();

		final long VK_MENU = 0x12L;
		boolean[] altGrMatchedOnPress = {false};
		boolean[] altGrMatchedOnRelease = {false};

		// AltGr press preceded by earlier WM_MOUSEMOVE with a different timestamp (t=100 vs t=200):
		// GLFW checks PeekMessageW(PM_NOREMOVE).message == WM_KEYDOWN && wParam == VK_MENU && next.time == GetMessageTime().
		ops.postAtTime(BoundedPumpPolicy.WM_MOUSEMOVE, 0L, 100, null);
		ops.postAtTime(BoundedPumpPolicy.WM_MOUSEMOVE, 0L, 105, null);
		ops.postAtTime(BoundedPumpPolicy.WM_KEYDOWN, BoundedPumpPolicy.VK_CONTROL, 200, () -> {
			Msg next = ops.queue.peekFirst();
			altGrMatchedOnPress[0] = next != null
				&& next.id == BoundedPumpPolicy.WM_KEYDOWN
				&& next.wParam == VK_MENU
				&& next.timeMs == ops.threadMessageTimeMs;
		});
		ops.postAtTime(BoundedPumpPolicy.WM_KEYDOWN, VK_MENU, 200, null);

		// AltGr release preceded by another WM_MOUSEMOVE (t=250 vs t=300):
		ops.postAtTime(BoundedPumpPolicy.WM_MOUSEMOVE, 0L, 250, null);
		ops.postAtTime(BoundedPumpPolicy.WM_KEYUP, BoundedPumpPolicy.VK_CONTROL, 300, () -> {
			Msg next = ops.queue.peekFirst();
			altGrMatchedOnRelease[0] = next != null
				&& next.id == BoundedPumpPolicy.WM_KEYUP
				&& next.wParam == VK_MENU
				&& next.timeMs == ops.threadMessageTimeMs;
		});
		ops.postAtTime(BoundedPumpPolicy.WM_KEYUP, VK_MENU, 300, null);

		assertTrue(policy.poll(ops, metrics));
		assertTrue(altGrMatchedOnPress[0],
			"GetMessageTime() during VK_CONTROL press must match paired Right Alt timestamp (not discarded WM_MOUSEMOVE)");
		assertTrue(altGrMatchedOnRelease[0],
			"GetMessageTime() during VK_CONTROL release must match paired Right Alt timestamp");
		assertEquals(List.of(
			BoundedPumpPolicy.WM_KEYDOWN, BoundedPumpPolicy.WM_KEYDOWN,
			BoundedPumpPolicy.WM_KEYUP, BoundedPumpPolicy.WM_KEYUP), ops.dispatched);
		assertEquals(3, metrics.staleMovesRemoved);

		// Real Left Ctrl (not paired with Right Alt) still drains moves before removal and preserves its timestamp.
		var realCtrlOps = new FakeOps();
		int[] realCtrlObservedTime = {-1};
		realCtrlOps.postAtTime(BoundedPumpPolicy.WM_MOUSEMOVE, 0L, 400, null);
		realCtrlOps.postAtTime(BoundedPumpPolicy.WM_KEYDOWN, BoundedPumpPolicy.VK_CONTROL, 500, () -> {
			realCtrlObservedTime[0] = realCtrlOps.threadMessageTimeMs;
		});
		assertTrue(policy.poll(realCtrlOps, metrics));
		assertEquals(500, realCtrlObservedTime[0], "Real VK_CONTROL dispatch must observe its own GetMessageTime()");
		assertEquals(List.of(BoundedPumpPolicy.WM_KEYDOWN), realCtrlOps.dispatched);

		// If WM_QUIT arrives during the pre-remove move drain, VK_CONTROL stays queued for vanilla and WM_QUIT is reposted.
		var quitOps = new FakeOps();
		quitOps.postAtTime(BoundedPumpPolicy.WM_KEYDOWN, BoundedPumpPolicy.VK_CONTROL, 600, null);
		quitOps.onMoveDiscard = () -> quitOps.postAtTime(BoundedPumpPolicy.WM_QUIT, 55L, 601, null);
		assertFalse(policy.poll(quitOps, metrics));
		assertEquals(BoundedPumpPolicy.HANDOFF_WM_QUIT, metrics.handoffReason);
		assertTrue(quitOps.dispatched.isEmpty(), "VK_CONTROL stays queued when WM_QUIT triggers handoff before removal");
		assertEquals(1, quitOps.queue.size());
		assertEquals(List.of(55L), quitOps.repostedQuits);

		// If eligibility drops during pre-remove move drain, VK_CONTROL stays queued for vanilla handoff.
		var focusLossOps = new FakeOps();
		focusLossOps.postAtTime(BoundedPumpPolicy.WM_KEYDOWN, BoundedPumpPolicy.VK_CONTROL, 700, null);
		focusLossOps.onMoveDiscard = () -> focusLossOps.eligible = false;
		assertFalse(policy.poll(focusLossOps, metrics));
		assertEquals(BoundedPumpPolicy.HANDOFF_LOST_ELIGIBILITY, metrics.handoffReason);
		assertTrue(focusLossOps.dispatched.isEmpty());
		assertEquals(1, focusLossOps.queue.size());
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
