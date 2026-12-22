package com.ephemera.core.terrain;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

class SectionTaskQueueTest {
	private static final long NOW = 500_000_000L;
	private final SectionTaskQueue<String> queue = new SectionTaskQueue<>(new String[1]);
	private final UploadPriority priority = new UploadPriority();

	private String poll() {
		priority.begin(1, NOW, 8, 8, 8, 1, 0, 0, 0, 0, 0);
		return queue.poll(priority, task -> task.startsWith("cancel"));
	}

	@Test void swapsRetainFifoTiesAndNeverSkipCancelledTails() {
		for (String task : List.of("cancel-a", "first", "second", "third", "cancel-b")) {
			queue.add(task, 0, 0, 0, 1, false, NOW);
		}
		assertEquals("first", poll());
		assertEquals(2, queue.size());
		assertEquals("second", poll());
		assertEquals("third", poll());
		assertNull(poll());
	}

	@Test void quotaAndAgeOverrideContinuousEdits() {
		queue.add("missing", 256, 0, 0, 0, false, NOW);
		for (int i = 0; i < 3; i++) queue.add("redo" + i, 0, 0, 0, 2, true, NOW);
		priority.edited(2, NOW);
		assertEquals("redo0", poll());
		assertEquals("redo1", poll());
		assertEquals("missing", poll());
		queue.add("old", 1024, 0, 0, 0, false, NOW - 100_000_000L);
		assertEquals("old", poll());
		var cancelled = new ArrayList<String>();
		queue.clear(cancelled::add);
		assertEquals(List.of("redo2"), cancelled);
		assertEquals(0, queue.size());
	}

	@Test void forwardConeVelocityAndEditExpiry() {
		queue.add("behind", -16, 0, 0, 1, false, NOW);
		queue.add("ahead", 16, 0, 0, 2, false, NOW);
		priority.edited(1, NOW - 250_000_001L);
		assertEquals("ahead", poll());
		queue.add("predicted", 32, 0, 0, 2, false, NOW);
		priority.begin(1, NOW, 8, 8, 8, 0, 0, 0, 999, 0, 0);
		assertEquals("predicted", queue.poll(priority, t -> false));
		queue.add("edit", 200, 0, 0, 9, false, NOW);
		priority.edited(9, NOW - 250_000_000L);
		assertEquals("edit", poll());
	}

	@Test @Timeout(10) void wakeupsAreBoundedAndDrainAllJobsEvenAfterABurst() throws Exception {
		assertEquals(8, ChunkBuildExecutor.threads(0, 20, 64));
		assertEquals(3, ChunkBuildExecutor.threads(0, 3, 28));
		assertEquals(1, ChunkBuildExecutor.threads(0, 3, 3));
		var jobs = new ConcurrentLinkedQueue<Integer>();
		var calls = new AtomicInteger();
		var finish = new CountDownLatch(5001);
		var burst = new CountDownLatch(5000);
		var pool = new ChunkBuildExecutor(2, Executors.defaultThreadFactory(), () -> !jobs.isEmpty());
		Runnable pump = () -> {
			if (jobs.poll() != null) {
				calls.incrementAndGet();
				burst.countDown();
				finish.countDown();
			}
		};
		try {
			for (int i = 0; i < 5000; i++) {
				jobs.add(i);
				pool.execute(pump);
			}
			assertTrue(burst.await(3, TimeUnit.SECONDS));
			jobs.add(5000);
			pool.execute(pump);
			assertTrue(finish.await(3, TimeUnit.SECONDS));
			assertEquals(5001, calls.get());
			assertTrue(pool.getLargestPoolSize() <= 2);
		} finally {
			pool.shutdown();
			assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
		}
		pool.execute(pump);
	}
}
