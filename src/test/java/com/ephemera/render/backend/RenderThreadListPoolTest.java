package com.ephemera.render.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Covers the Wave 9A {@link RenderThreadListPool}: recycled lists come back cleared and by identity,
 * the pool never holds more than {@link RenderThreadListPool#MAX_POOLED} lists or an oversized one,
 * only plain {@code ArrayList}s are parked, and other threads always fall back to allocation.
 * The render thread is bound directly so {@code RenderSystem} is never touched.
 */
final class RenderThreadListPoolTest {
	@BeforeEach
	void bindToTestThread() {
		RenderThreadListPool.reset();
		RenderThreadListPool.bindRenderThread(Thread.currentThread());
	}

	@AfterEach
	void unbind() {
		RenderThreadListPool.reset();
		RenderThreadListPool.bindRenderThread(null);
		RenderThreadListPool.setFeatureGroupGate(-1);
	}

	@Test
	void recycledListComesBackClearedByIdentity() {
		ArrayList<String> list = new ArrayList<>();
		list.add("stale-a");
		list.add("stale-b");
		assertTrue(RenderThreadListPool.recycle(list));
		assertTrue(list.isEmpty(), "recycle must clear before parking");
		assertEquals(1, RenderThreadListPool.pooledCount());

		ArrayList<String> borrowed = RenderThreadListPool.borrow();
		assertSame(list, borrowed);
		assertTrue(borrowed.isEmpty());
		assertEquals(0, RenderThreadListPool.pooledCount());
		assertNotSame(borrowed, RenderThreadListPool.borrow(), "an empty pool allocates");
	}

	@Test
	void poolIsBoundedAndLifo() {
		List<ArrayList<Object>> lists = new ArrayList<>();
		for (int i = 0; i < RenderThreadListPool.MAX_POOLED + 5; i++) {
			ArrayList<Object> list = new ArrayList<>();
			list.add(i);
			lists.add(list);
			assertEquals(i < RenderThreadListPool.MAX_POOLED, RenderThreadListPool.recycle(list));
			assertTrue(list.isEmpty(), "a list the pool rejects is still cleared");
		}
		assertEquals(RenderThreadListPool.MAX_POOLED, RenderThreadListPool.pooledCount());
		for (int i = RenderThreadListPool.MAX_POOLED - 1; i >= 0; i--) {
			ArrayList<Object> borrowed = RenderThreadListPool.borrow();
			assertSame(lists.get(i), borrowed);
			assertTrue(borrowed.isEmpty());
		}
		assertEquals(0, RenderThreadListPool.pooledCount());
	}

	@Test
	void oversizedListsAreNeverParkedAndAreTrimmedWhenKept() {
		ArrayList<Integer> huge = new ArrayList<>();
		for (int i = 0; i <= RenderThreadListPool.MAX_RETAINED_SIZE; i++) {
			huge.add(i);
		}
		assertFalse(RenderThreadListPool.recycle(huge));
		assertTrue(huge.isEmpty());
		assertEquals(0, RenderThreadListPool.pooledCount());

		ArrayList<Integer> kept = new ArrayList<>();
		for (int i = 0; i <= RenderThreadListPool.MAX_RETAINED_SIZE; i++) {
			kept.add(i);
		}
		assertTrue(RenderThreadListPool.clearForReuse(kept), "a list past the cap is trimmed");
		assertTrue(kept.isEmpty());

		ArrayList<Integer> small = new ArrayList<>(List.of(1, 2, 3));
		assertFalse(RenderThreadListPool.clearForReuse(small));
		assertTrue(small.isEmpty());
	}

	@Test
	void onlyPlainArrayListsAreParked() {
		assertFalse(RenderThreadListPool.recycle(null));
		assertFalse(RenderThreadListPool.recycle(new LinkedList<>(List.of("x"))));
		assertFalse(RenderThreadListPool.recycle(new ArrayList<Object>() {}));
		assertFalse(RenderThreadListPool.recycle(List.of()));
		assertEquals(0, RenderThreadListPool.pooledCount());
	}

	@Test
	void otherThreadsAllocateAndNeverPark() throws Exception {
		ArrayList<String> parked = new ArrayList<>();
		assertTrue(RenderThreadListPool.recycle(parked));

		AtomicReference<Object> borrowedOffThread = new AtomicReference<>();
		AtomicReference<Boolean> recycledOffThread = new AtomicReference<>();
		ArrayList<String> foreign = new ArrayList<>(List.of("foreign"));
		Thread worker = new Thread(() -> {
			borrowedOffThread.set(RenderThreadListPool.borrow());
			recycledOffThread.set(RenderThreadListPool.recycle(foreign));
		});
		worker.start();
		worker.join();

		assertNotSame(parked, borrowedOffThread.get(), "off-thread borrow must not take a parked list");
		assertFalse(recycledOffThread.get());
		assertEquals(List.of("foreign"), foreign, "off-thread recycle leaves the list untouched");
		assertEquals(1, RenderThreadListPool.pooledCount());
		assertSame(parked, RenderThreadListPool.borrow());
	}

	@Test
	void featureGroupGateCanBeClosed() {
		RenderThreadListPool.setFeatureGroupGate(0);
		assertFalse(RenderThreadListPool.featureGroupPoolingAllowed());
		RenderThreadListPool.setFeatureGroupGate(1);
		assertTrue(RenderThreadListPool.featureGroupPoolingAllowed());
	}
}
