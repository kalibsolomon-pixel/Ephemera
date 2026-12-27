package com.ephemera.render.terrain;

import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TerrainUploadQueueTest {
	private final TerrainUploadQueue queue = new TerrainUploadQueue();

	private int pick(int limit, long now) {
		return queue.pick(limit, now, 0, 0, 0, 1, 0, 0, 0, 0, 0);
	}

	@Test
	void matchingVertexAndIndexCountOnceAndIndexOnlyWorkStillRuns() {
		queue.collect(1, Set.of("mesh", "cancelled"), Set.of("cancelled"));
		queue.collect(1, Set.of("mesh"), Set.of());
		queue.collect(2, Set.of("resort"), Set.of());
		assertEquals(3, pick(2, 1));
		assertTrue(queue.admitted("mesh"));
		assertTrue(queue.admitted("resort"));
		assertFalse(queue.admitted("cancelled"));
		queue.finish(3);
		assertFalse(queue.hasBacklog());
		assertFalse(queue.admitted("mesh"));
	}

	@Test
	void minimumBudgetMakesProgressAndInterruptedLayersWinNextPass() {
		for (int bit : new int[]{1, 2, 4}) queue.collect(bit, Set.of("a", "b"), Set.of());
		assertEquals(7, pick(1, 1));
		String first = queue.admitted("a") ? "a" : "b";
		String other = first.equals("a") ? "b" : "a";
		assertFalse(queue.admitted(other));
		queue.finish(1);
		queue.collect(1, Set.of(other), Set.of());
		for (int bit : new int[]{2, 4}) queue.collect(bit, Set.of("a", "b"), Set.of());
		assertEquals(6, pick(2, 200_000_000));
		assertTrue(queue.admitted(first));
		assertFalse(queue.admitted(other));
		queue.finish(6);
		assertTrue(queue.hasBacklog());
		queue.collect(1, Set.of("new", other), Set.of());
		assertEquals(1, pick(1, 200_000_001));
		assertTrue(queue.admitted(other));
		queue.finish(1);
		assertTrue(queue.hasBacklog());
		queue.clear();
		assertFalse(queue.hasBacklog());
	}

	@Test
	void chargesDistinctLayerCostsAndDropsCancelledWork() {
		for (int bit : new int[]{1, 2}) queue.collect(bit, Set.of("a", "b", "c"), Set.of());
		assertEquals(3, pick(3, 1));
		assertEquals(1, Set.of("a", "b", "c").stream().filter(queue::admitted).count());
		queue.finish(1);
		queue.collect(2, Set.of("a", "b", "c"), Set.of("a", "b", "c"));
		assertEquals(0, pick(1, 5));
		queue.finish(0);
		queue.clear();
		assertEquals(0, pick(1, 9));
		queue.finish(0);
	}
}
