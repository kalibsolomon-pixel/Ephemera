package com.ephemera.render.backend;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VulkanDiagTrackerTest {
	@Test
	void concurrentSnapshotsAccountForEveryWorkerUpdate() throws Exception {
		int samples = 50_000;
		CountDownLatch firstSample = new CountDownLatch(1);
		CountDownLatch firstReport = new CountDownLatch(1);
		VulkanDiagTracker.takeWorkerTimings();

		try (var executor = Executors.newSingleThreadExecutor()) {
			Future<?> writer = executor.submit(() -> {
				for (int i = 0; i < samples; i++) {
					VulkanDiagTracker.recordWorkerSubmit(3);
					VulkanDiagTracker.recordWorkerPresentAcquire(5, 7);
					if (i == 0) {
						firstSample.countDown();
						assertTrue(firstReport.await(5, TimeUnit.SECONDS));
					}
				}
				return null;
			});
			assertTrue(firstSample.await(5, TimeUnit.SECONDS));
			long jobs = 0;
			long submitNs = 0;
			do {
				var snapshot = VulkanDiagTracker.takeWorkerTimings();
				assertEquals(snapshot.jobs() * 5, snapshot.presentNs());
				assertEquals(snapshot.jobs() * 7, snapshot.acquireNs());
				jobs += snapshot.jobs();
				submitNs += snapshot.submitNs();
				firstReport.countDown();
			} while (!writer.isDone());
			writer.get();
			var tail = VulkanDiagTracker.takeWorkerTimings();
			assertEquals(tail.jobs() * 5, tail.presentNs());
			assertEquals(tail.jobs() * 7, tail.acquireNs());
			assertEquals(samples, jobs + tail.jobs());
			assertEquals(samples * 3L, submitNs + tail.submitNs());
			assertEquals(new VulkanDiagTracker.WorkerTimings(0, 0, 0, 0), VulkanDiagTracker.takeWorkerTimings());
		}
	}
}
