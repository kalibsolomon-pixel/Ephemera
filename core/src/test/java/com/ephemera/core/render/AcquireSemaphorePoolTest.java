package com.ephemera.core.render;

import java.util.ArrayDeque;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AcquireSemaphorePoolTest {
	@Test
	void semaphoreStaysBusyUntilItsWaitingSubmitCompletes() {
		var pool = new AcquireSemaphorePool(2);
		int a = pool.reserve(0L);
		int b = pool.reserve(0L);
		assertNotEquals(a, b);
		assertEquals(-1, pool.reserve(0L), "both are acquiring");
		pool.acquired(a, true);
		pool.waitedBy(a, 7L);
		assertTrue(pool.busy(a, 6L));
		assertEquals(-1, pool.reserve(6L), "submit 7 still waits on it");
		assertEquals(a, pool.reserve(7L));
	}

	@Test
	void failedAcquireLeavesTheSemaphoreUnsignaled() {
		var pool = new AcquireSemaphorePool(1);
		int a = pool.reserve(0L);
		pool.acquired(a, false);
		assertFalse(pool.busy(a, Long.MIN_VALUE));
		assertThrows(IllegalStateException.class, () -> pool.acquired(a, true), "no acquire is pending on it");
		assertEquals(a, pool.reserve(Long.MIN_VALUE));
	}

	@Test
	void signaledSemaphoreIsNeverReusedWithoutAWaitOrIdle() {
		var pool = new AcquireSemaphorePool(3);
		int a = pool.reserve(0L);
		pool.acquired(a, true);
		for (int i = 0; i < 10; i++) {
			int next = pool.reserve(Long.MAX_VALUE);
			if (next < 0) break;
			assertNotEquals(a, next);
			pool.acquired(next, false);
		}
		pool.idle();
		assertFalse(pool.busy(a, Long.MIN_VALUE), "a drain waited on it and idled the queue");
	}

	@Test
	void vanillaCursorLandsOnTheChosenSemaphore() {
		var pool = new AcquireSemaphorePool(8);
		for (int i = 0; i < 8; i++) {
			assertEquals(i, (pool.vanillaCursorFor(i) + 1) % 8);
		}
		int free = pool.nextFree(0L);
		assertEquals(free, pool.nextFree(0L), "peeking does not reserve");
	}

	@Test
	void vanillaWaitsAreTrackedFromAnyState() {
		var pool = new AcquireSemaphorePool(2);
		int free = pool.nextFree(0L);
		pool.waitedBy(free, 5L);
		assertTrue(pool.busy(free, 4L));
		assertFalse(pool.busy(free, 5L));
	}

	/**
	 * Uncapped steady state: three submits in flight, two images acquired ahead and one being
	 * acquired. Eight semaphores must never run out and never hand out a busy one.
	 */
	@Test
	void eightSemaphoresCoverThreeSubmitsAndTwoPreAcquires() {
		var pool = new AcquireSemaphorePool(8);
		var ready = new ArrayDeque<Integer>();
		long submit = 2L;
		for (int i = 0; i < 2; i++) {
			int s = pool.reserve(0L);
			pool.acquired(s, true);
			ready.add(s);
		}
		for (int frame = 0; frame < 5_000; frame++) {
			// Blit pops the oldest image and its submit waits on the semaphore.
			int used = ready.poll();
			pool.waitedBy(used, submit);
			submit++;
			long completed = submit - SubmitDepth.MAX;
			// Present tops the queue back up to two.
			int s = pool.reserve(completed);
			assertTrue(s >= 0, "ran out at frame " + frame);
			assertFalse(ready.contains(s));
			pool.acquired(s, true);
			ready.add(s);
			assertTrue(pool.busyCount(completed) <= 2 + SubmitDepth.MAX);
		}
	}
}
