package com.ephemera.render.backend;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GlSharedFenceTest {
	@Test
	void oldestSlotStillRequiresItsFenceBeforeReuse() {
		for (int slots : new int[]{2, 3}) {
			for (long next = slots; next < 1000; next++) {
				assertFalse(GlSharedFence.retired(next, next - slots, slots));
				assertFalse(GlSharedFence.retired(next, next - 1, slots));
				assertTrue(GlSharedFence.retired(next, next - slots - 1, slots));
			}
		}
	}

	@Test
	void closeIsNoOpAndCompletionLatchesOnceSubmittedWorkRetires() {
		var done = new AtomicBoolean(false);
		var calls = new AtomicInteger();
		GlEncoderBridge stub = (submitIndex, timeoutNs) -> {
			assertEquals(17L, submitIndex);
			calls.incrementAndGet();
			return done.get();
		};

		var fence = new GlSharedFence(stub, 17L);
		assertFalse(fence.awaitCompletion(0L));
		assertEquals(1, calls.get());
		// Closing one caller's handle must not falsely report complete to another caller.
		fence.close();
		assertFalse(fence.awaitCompletion(0L));
		assertEquals(2, calls.get());
		// Once the GPU retires submit 17, completion latches without further encoder queries.
		done.set(true);
		assertTrue(fence.awaitCompletion(0L));
		assertEquals(3, calls.get());
		assertTrue(fence.awaitCompletion(0L));
		assertEquals(3, calls.get());
	}
}
