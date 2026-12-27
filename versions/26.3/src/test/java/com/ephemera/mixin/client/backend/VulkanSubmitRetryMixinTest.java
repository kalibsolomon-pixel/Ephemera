package com.ephemera.mixin.client.backend;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class VulkanSubmitRetryMixinTest {
	private final VulkanSubmitRetryMixin hook = new VulkanSubmitRetryMixin() {};

	@Test
	void lateSignalRetiresOnlyTheOriginalSubmit() {
		List<Long> waits = new ArrayList<>();
		assertTrue(hook.ephemera$awaitFrame(null, 91L, 5_000_000_000L, args -> {
			assertEquals(91L, args[1]);
			waits.add((long) args[2]);
			return waits.size() == 4;
		}));
		assertEquals(List.of(16_000_000L, 16_000_000L, 16_000_000L, 16_000_000L), waits);
	}

	@Test
	void finalRetryCanStillRecoverAndShortPollsAreNeverExtended() {
		List<Long> waits = new ArrayList<>();
		assertTrue(hook.ephemera$awaitFrame(null, 91L, 5_000_000_000L, args -> {
			assertEquals(91L, args[1]);
			waits.add((long) args[2]);
			return waits.size() == 314;
		}));
		assertEquals(5_000_000_000L, waits.subList(0, 313).stream().mapToLong(Long::longValue).sum());
		assertEquals(16_000_000L, waits.getLast());
		waits.clear();
		for (long timeout : new long[] {0L, 500_000L, 16_000_000L}) {
			assertFalse(hook.ephemera$awaitFrame(null, 92L, timeout, args -> {
				waits.add((long) args[2]);
				return false;
			}));
		}
		assertEquals(List.of(0L, 500_000L, 16_000_000L), waits);
	}

	@Test
	void stalledTimelineStillFailsAfterUnifiedBudgetAndSkipsRedundantFollowup() {
		List<Long> waits = new ArrayList<>();
		assertFalse(hook.ephemera$awaitFrame(null, 91L, 5_000_000_000L, args -> {
			waits.add((long) args[2]);
			return false;
		}));
		assertTrue(waits.stream().allMatch(ns -> ns > 0 && ns <= 16_000_000L));
		assertEquals(15_000_000_000L, waits.stream().mapToLong(Long::longValue).sum());

		// Vanilla 26.4+ immediately calls awaitSubmitCompletion(sameIndex, 1s); skip that redundant wait.
		int[] followupCalls = {0};
		assertFalse(hook.ephemera$awaitFrame(null, 91L, 1_000_000_000L, args -> {
			followupCalls[0]++;
			return true;
		}));
		assertEquals(0, followupCalls[0], "redundant 1s follow-up for same timed-out index must be skipped");

		// Any other 1s wait (different index) passes straight through untouched.
		assertTrue(hook.ephemera$awaitFrame(null, 92L, 1_000_000_000L, args -> {
			followupCalls[0]++;
			return true;
		}));
		assertEquals(1, followupCalls[0], "unrelated 1s waits must pass through");
	}

	@Test
	void successAndErrorsReturnImmediately() {
		int[] calls = {0};
		assertTrue(hook.ephemera$awaitFrame(null, 91L, 5_000_000_000L, args -> ++calls[0] == 1));
		var failure = new IllegalStateException("submit failed");
		assertSame(failure, assertThrows(IllegalStateException.class, () ->
			hook.ephemera$awaitFrame(null, 92L, 5_000_000_000L, args -> {
				calls[0]++;
				throw failure;
			})));
		assertEquals(2, calls[0]);
	}
}
