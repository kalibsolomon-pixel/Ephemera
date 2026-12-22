package com.ephemera.render.backend;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.opengl.GL32C.*;

final class GlFrameWaitTest {
	@Test
	void onlyUncappedOldestFrameCanPoll() {
		assertTrue(GlFrameWait.eligible(42, 40, Long.MAX_VALUE, true));
		assertFalse(GlFrameWait.eligible(42, 40, Long.MAX_VALUE, false));
		assertFalse(GlFrameWait.eligible(42, 41, Long.MAX_VALUE, true));
		assertTrue(GlFrameWait.eligible(42, 39, Long.MAX_VALUE, true), "three submits in flight");
		assertFalse(GlFrameWait.eligible(42, 38, Long.MAX_VALUE, true));
		assertFalse(GlFrameWait.eligible(42, 40, 0, true));
		assertFalse(GlFrameWait.eligible(42, 40, 1000, true));
	}

	@Test
	void shortWaitFlushesOnceAndStopsAtCompletionOrFailure() {
		for (int result : new int[]{GL_ALREADY_SIGNALED, GL_CONDITION_SATISFIED, GL_WAIT_FAILED}) {
			int[] calls = {0};
			var wait = new GlFrameWait((fence, flags, timeout) -> {
				assertEquals(3L, fence);
				assertEquals(0L, timeout);
				assertEquals(calls[0] == 0 ? GL_SYNC_FLUSH_COMMANDS_BIT : 0, flags);
				return calls[0]++ == 0 ? GL_TIMEOUT_EXPIRED : result;
			}, () -> 0L);
			assertEquals(result, wait.await(3L));
			assertEquals(2, calls[0]);
		}
	}

	@Test
	void longWaitBlocksOnTheSameFenceThenBacksOffAndRetries() {
		int[] polls = {0};
		long[] clock = {0};
		var wait = new GlFrameWait((fence, flags, timeout) -> {
			assertEquals(9L, fence);
			if (timeout == 0L) {
				polls[0]++;
				return GL_TIMEOUT_EXPIRED;
			}
			assertEquals(Long.MAX_VALUE, timeout);
			return GL_CONDITION_SATISFIED;
		}, () -> clock[0] += 100_000L);
		assertEquals(GL_CONDITION_SATISFIED, wait.await(9L));
		int before = polls[0];
		assertTrue(before > 0);
		assertEquals(GL_CONDITION_SATISFIED, wait.await(9L));
		assertEquals(before + 1, polls[0]);
		for (int i = 0; i < 32; i++) wait.await(9L);
		assertTrue(polls[0] > before + 33);
	}
}
