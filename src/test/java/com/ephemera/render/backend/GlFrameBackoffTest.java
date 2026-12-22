package com.ephemera.render.backend;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.opengl.GL32C.*;

final class GlFrameBackoffTest {
	@Test
	void immediateCompletionClearsBackoffWithoutASecondFlush() {
		long[] clock = {0};
		int[] calls = {0};
		var wait = new GlFrameWait((fence, flags, timeout) -> {
			int step = calls[0]++;
			assertEquals(7L, fence);
			assertEquals(step == 0 || step == 3 || step == 5 || step == 6 ? GL_SYNC_FLUSH_COMMANDS_BIT : 0, flags);
			assertEquals(step == 2 || step == 4 ? -1L : 0L, timeout);
			return switch (step) {
				case 2, 4 -> GL_CONDITION_SATISFIED;
				case 5 -> GL_ALREADY_SIGNALED;
				case 7 -> GL_WAIT_FAILED;
				default -> GL_TIMEOUT_EXPIRED;
			};
		}, () -> clock[0] += 100_000L);
		assertTrue(GlFrameWait.eligible(8, 5, -1, true));
		assertEquals(GL_CONDITION_SATISFIED, wait.await(7, -1));
		assertEquals(GL_CONDITION_SATISFIED, wait.await(7, -1));
		assertEquals(GL_ALREADY_SIGNALED, wait.await(7, -1));
		assertEquals(GL_WAIT_FAILED, wait.await(7, -1));
		assertEquals(8, calls[0]);
	}

	@Test
	void finiteTimeoutIsForwardedOnce() {
		int[] calls = {0};
		var wait = new GlFrameWait((fence, flags, timeout) -> {
			assertEquals(13, timeout);
			assertEquals(GL_SYNC_FLUSH_COMMANDS_BIT, flags);
			calls[0]++;
			return GL_TIMEOUT_EXPIRED;
		}, () -> fail("unexpected spin"));
		assertEquals(GL_TIMEOUT_EXPIRED, wait.await(1, 13));
		assertEquals(1, calls[0]);
	}
}
