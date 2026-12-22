package com.ephemera.engine.worldgen;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class YieldingQueueTest {
	private final ArrayDeque<Runnable> pool = new ArrayDeque<>();
	private final List<String> ran = new ArrayList<>();

	private void runNext() {
		pool.remove().run();
	}

	@Test
	void newerWorkGetsATurnAfterEveryTask() {
		YieldingQueue queue = new YieldingQueue(pool::add, 1);
		for (int i = 0; i < 3; i++) {
			String name = "ring" + i;
			queue.execute(() -> ran.add(name));
		}
		assertEquals(1, pool.size());
		pool.add(() -> ran.add("chunk"));
		while (!pool.isEmpty()) runNext();
		assertEquals(List.of("ring0", "chunk", "ring1", "ring2"), ran);
	}

	@Test
	void hurryHandsTheRestToThePool() {
		YieldingQueue queue = new YieldingQueue(pool::add, 2);
		for (int i = 0; i < 6; i++) queue.execute(() -> ran.add("ring"));
		assertEquals(2, pool.size());
		queue.hurry();
		assertEquals(8, pool.size());
		queue.execute(() -> ran.add("late"));
		assertEquals(9, pool.size());
		while (!pool.isEmpty()) runNext();
		assertEquals(7, ran.size());
	}

	@Test
	void startsAgainAfterRunningDry() {
		YieldingQueue queue = new YieldingQueue(pool::add, 1);
		queue.execute(() -> ran.add("a"));
		while (!pool.isEmpty()) runNext();
		queue.execute(() -> ran.add("b"));
		while (!pool.isEmpty()) runNext();
		assertEquals(List.of("a", "b"), ran);
	}

	@Test
	void everyTaskRunsOnceWhenHurriedFromAnotherThread() {
		try (ForkJoinPool workers = new ForkJoinPool(4)) {
			for (int round = 0; round < 200; round++) {
				YieldingQueue queue = new YieldingQueue(workers, 2);
				AtomicInteger count = new AtomicInteger();
				List<CompletableFuture<Void>> all = Collections.synchronizedList(new ArrayList<>());
				CompletableFuture<Void> hurry = CompletableFuture.runAsync(queue::hurry);
				IntStream.range(0, 50).forEach(i -> all.add(CompletableFuture.runAsync(count::incrementAndGet, queue)));
				hurry.join();
				CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).join();
				assertEquals(50, count.get());
			}
		}
	}
}
