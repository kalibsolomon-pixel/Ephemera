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
		assertTrue(GlFrameWait.eligible(42, 38, Long.MAX_VALUE, true), "four submits in flight");
		assertFalse(GlFrameWait.eligible(42, 37, Long.MAX_VALUE, true));
		assertFalse(GlFrameWait.eligible(42, 40, 0, true));
		assertFalse(GlFrameWait.eligible(42, 40, 1000, true));
	}

	@Test
	void fastPathReturnsImmediatelyOnFirstZeroTimeoutPoll() {
		for (int result : new int[]{GL_ALREADY_SIGNALED, GL_CONDITION_SATISFIED, GL_WAIT_FAILED}) {
			int[] calls = {0};
			var wait = new GlFrameWait((fence, flags, timeout) -> {
				assertEquals(3L, fence);
				assertEquals(0L, timeout);
				assertEquals(GL_SYNC_FLUSH_COMMANDS_BIT, flags);
				calls[0]++;
				return result;
			}, () -> fail("no spin clock read expected"));
			assertEquals(result, wait.await(3L));
			assertEquals(1, calls[0]);
		}
	}

	@Test
	void expiredPollFallsStraightThroughToSingleBlockingWaitWithoutSpin() {
		int[] calls = {0};
		var wait = new GlFrameWait((fence, flags, timeout) -> {
			assertEquals(9L, fence);
			int step = calls[0]++;
			if (step == 0) {
				assertEquals(GL_SYNC_FLUSH_COMMANDS_BIT, flags);
				assertEquals(0L, timeout);
				return GL_TIMEOUT_EXPIRED;
			}
			assertEquals(0, flags);
			assertEquals(Long.MAX_VALUE, timeout);
			return GL_CONDITION_SATISFIED;
		}, () -> fail("no spin clock read expected"));
		assertEquals(GL_CONDITION_SATISFIED, wait.await(9L));
		assertEquals(2, calls[0]);
	}
}
