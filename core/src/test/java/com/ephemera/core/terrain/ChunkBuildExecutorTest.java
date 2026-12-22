package com.ephemera.core.terrain;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ChunkBuildExecutorTest {
	@Test
	void workerExceptionRespawnsWithoutLosingRemainingWork() throws Exception {
		AtomicInteger remaining = new AtomicInteger(3);
		AtomicInteger succeeded = new AtomicInteger();
		CountDownLatch done = new CountDownLatch(2);
		ChunkBuildExecutor pool = new ChunkBuildExecutor(1, r -> {
			Thread t = new Thread(r, "test-chunk-build");
			t.setDaemon(true);
			t.setUncaughtExceptionHandler((th, ex) -> {});
			return t;
		}, () -> remaining.get() > 0);
		try {
			Runnable pump = () -> {
				int n = remaining.getAndDecrement();
				if (n == 3) {
					throw new RuntimeException("simulated worker failure");
				}
				if (n > 0) {
					succeeded.incrementAndGet();
					done.countDown();
				}
			};
			pool.execute(pump);
			pool.execute(pump);
			assertTrue(done.await(5, TimeUnit.SECONDS), "remaining tasks should finish after worker throw");
			assertEquals(2, succeeded.get());
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void shutdownNowRejectsFutureSubmitsCleanly() {
		ChunkBuildExecutor pool = new ChunkBuildExecutor(1, Thread::new, () -> false);
		assertTrue(pool.shutdownNow().isEmpty());
		assertDoesNotThrow(() -> pool.execute(() -> {}));
	}
}
