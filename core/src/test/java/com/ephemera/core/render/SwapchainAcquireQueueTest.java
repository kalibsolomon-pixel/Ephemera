package com.ephemera.core.render;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SwapchainAcquireQueueTest {
	private static final int SUCCESS = 0;
	private static final int SUBOPTIMAL = 1000001003;
	private static final int OUT_OF_DATE = -1000001004;
	private static final int TIMEOUT = 2;

	@Test
	void resultsComeBackInOfferOrder() {
		var queue = new SwapchainAcquireQueue();
		assertTrue(queue.offer(5));
		assertTrue(queue.offer(6));
		assertEquals(2, queue.outstanding());
		assertFalse(queue.ready());
		assertFalse(queue.poll());
		queue.publish(true, SUCCESS, 1);
		assertTrue(queue.ready());
		assertTrue(queue.poll());
		assertEquals(5, queue.lastSemaphore());
		assertEquals(1, queue.lastImage());
		assertTrue(queue.lastSignaled(SUCCESS, SUBOPTIMAL));
		queue.publish(true, SUBOPTIMAL, 2);
		assertTrue(queue.poll());
		assertEquals(6, queue.lastSemaphore());
		assertTrue(queue.lastSignaled(SUCCESS, SUBOPTIMAL));
		assertFalse(queue.pending());
	}

	@Test
	void capacityBoundsOutstandingAcquires() {
		var queue = new SwapchainAcquireQueue();
		for (int i = 0; i < SwapchainAcquireQueue.CAPACITY; i++) {
			assertTrue(queue.offer(i));
		}
		assertFalse(queue.offer(9));
		queue.publish(false, OUT_OF_DATE, -1);
		assertTrue(queue.poll());
		assertTrue(queue.offer(9));
	}

	/** Ported from the single-slot PendingAcquire: only signaled semaphores drain, and only once. */
	@Test
	void drainReturnsOnlySignaledUnconsumedSemaphoresOnce() {
		var queue = new SwapchainAcquireQueue();
		int[] results = {SUCCESS, SUBOPTIMAL, TIMEOUT, OUT_OF_DATE};
		for (int i = 0; i < results.length; i++) {
			queue.offer(10 + i);
			queue.publish(results[i] != TIMEOUT, results[i], i);
		}
		List<Integer> drained = new ArrayList<>();
		List<Integer> unsignaled = new ArrayList<>();
		assertEquals(2, queue.drain(SUCCESS, SUBOPTIMAL, drained::add, unsignaled::add));
		assertEquals(List.of(10, 11), drained);
		assertEquals(List.of(12, 13), unsignaled);
		drained.clear();
		unsignaled.clear();
		assertEquals(0, queue.drain(SUCCESS, SUBOPTIMAL, drained::add, unsignaled::add));
		assertTrue(drained.isEmpty());
		assertTrue(unsignaled.isEmpty());
	}

	@Test
	void drainRefusesWhileTheWorkerStillRuns() {
		var queue = new SwapchainAcquireQueue();
		queue.offer(1);
		assertThrows(IllegalStateException.class, () -> queue.drain(SUCCESS, SUBOPTIMAL, s -> {}));
	}

	@Test
	void consumedImageIsNotDrainedAgain() {
		var queue = new SwapchainAcquireQueue();
		queue.offer(3);
		queue.offer(4);
		queue.publish(true, SUCCESS, 0);
		queue.publish(true, SUCCESS, 1);
		assertTrue(queue.poll());
		List<Integer> drained = new ArrayList<>();
		queue.drain(SUCCESS, SUBOPTIMAL, drained::add);
		assertEquals(List.of(4), drained);
	}

	@Test
	void workerThreadPublishesEveryOfferInOrder() throws Exception {
		var queue = new SwapchainAcquireQueue();
		int total = 200_000;
		var failure = new AtomicReference<Throwable>();
		var offered = new java.util.concurrent.atomic.AtomicLong();
		Thread worker = Thread.ofPlatform().daemon().start(() -> {
			try {
				for (int i = 0; i < total; i++) {
					while (offered.get() <= i) Thread.onSpinWait();
					queue.publish(true, SUCCESS, i);
				}
			} catch (Throwable t) {
				failure.set(t);
			}
		});
		int next = 0;
		int polled = 0;
		while (polled < total) {
			if (next < total && queue.offer(next & 0xFF)) {
				next++;
				offered.set(next);
			}
			if (queue.poll()) {
				assertEquals(polled, queue.lastImage());
				assertEquals(polled & 0xFF, queue.lastSemaphore());
				polled++;
			}
		}
		worker.join(5000);
		assertNull(failure.get());
	}
}
