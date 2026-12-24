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
			return waits.size() == 2;
		}));
		assertEquals(List.of(16_000_000L, 4_984_000_000L), waits);
	}

	@Test
	void finalRetryCanStillRecoverAndShortPollsAreNeverExtended() {
		List<Long> waits = new ArrayList<>();
		assertTrue(hook.ephemera$awaitFrame(null, 91L, 5_000_000_000L, args -> {
			assertEquals(91L, args[1]);
			waits.add((long) args[2]);
			return waits.size() == 3;
		}));
		assertEquals(List.of(16_000_000L, 4_984_000_000L, 1_000_000_000L), waits);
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
	void stalledTimelineStillFailsAfterOneRetry() {
		List<Long> waits = new ArrayList<>();
		assertFalse(hook.ephemera$awaitFrame(null, 91L, 5_000_000_000L, args -> {
			waits.add((long) args[2]);
			return false;
		}));
		assertEquals(List.of(16_000_000L, 4_984_000_000L, 1_000_000_000L), waits);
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
