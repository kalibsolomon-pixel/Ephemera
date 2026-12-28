package com.ephemera.core.render;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RetiringPoolTest {
	/** A slot fenced at a submit index; it retires once that submit completed. */
	private static final class Slot {
		final int size;
		long fence = Long.MIN_VALUE;
		boolean destroyed;

		Slot(int size) {
			this.size = size;
		}
	}

	private long completed;

	private RetiringPool<Slot> pool(int max) {
		return new RetiringPool<>(new RetiringPool.Retirement<>() {
			@Override
			public boolean done(Slot slot) {
				return slot.fence <= completed;
			}

			@Override
			public void destroy(Slot slot) {
				slot.destroyed = true;
			}
		}, max);
	}

	@Test
	void deviceCloseReleasesBothFreeAndPendingSlotsWithoutWaiting() {
		var pool = pool(2);
		Slot free = new Slot(64);
		Slot pending = new Slot(128);
		pending.fence = Long.MAX_VALUE;
		pool.created();
		pool.created();
		pool.retire(free);
		pool.retire(pending);
		pool.poll();
		assertEquals(1, pool.busy());
		assertEquals(1, pool.freeCount());
		pool.enqueueForDeviceClose();
		assertTrue(free.destroyed);
		assertTrue(pending.destroyed);
		assertEquals(0, pool.live());
		assertNull(pool.acquire(s -> true));
	}

	@Test
	void slotIsReusedOnlyAfterItsFenceSignals() {
		RetiringPool<Slot> pool = pool(4);
		assertNull(pool.acquire(s -> true));
		assertTrue(pool.canCreate());
		Slot slot = new Slot(64);
		pool.created();
		slot.fence = 7L;
		pool.retire(slot);
		completed = 6L;
		assertNull(pool.acquire(s -> true), "submit 7 is still in flight");
		assertEquals(1, pool.busy());
		completed = 7L;
		assertSame(slot, pool.acquire(s -> true));
		assertEquals(0, pool.busy());
	}

	@Test
	void fullPoolFallsBackInsteadOfHandingOutABusySlot() {
		RetiringPool<Slot> pool = pool(2);
		for (int i = 0; i < 2; i++) {
			assertNull(pool.acquire(s -> true));
			assertTrue(pool.canCreate());
			pool.created();
			Slot slot = new Slot(64);
			slot.fence = 100L + i;
			pool.retire(slot);
		}
		completed = 0L;
		assertNull(pool.acquire(s -> true));
		assertFalse(pool.canCreate(), "the caller must take the CPU path");
	}

	@Test
	void undersizedFreeSlotIsDroppedWhenFullSoABiggerOneCanBeCreated() {
		RetiringPool<Slot> pool = pool(1);
		pool.acquire(s -> true);
		pool.created();
		Slot small = new Slot(16);
		pool.retire(small);
		assertNull(pool.acquire(s -> s.size >= 64));
		assertTrue(small.destroyed);
		assertTrue(pool.canCreate());
	}

	/**
	 * Uncapped frames keep up to {@link SubmitDepth#MAX} submits in flight and each frame takes a
	 * fresh slot. No slot may ever be written while a submit that reads it is still running.
	 */
	@Test
	void submitDepthThreeNeverRewritesASlotTheGpuStillReads() {
		RetiringPool<Slot> pool = pool(8);
		Random random = new Random(1234);
		List<Slot> all = new ArrayList<>();
		completed = 0L;
		for (long submit = 1L; submit < 5_000L; submit++) {
			int depth = random.nextBoolean() ? SubmitDepth.MAX : SubmitDepth.VANILLA;
			completed = Math.max(completed, SubmitDepth.retireIndex(submit, depth));
			Slot slot = pool.acquire(s -> true);
			if (slot == null) {
				assertTrue(pool.canCreate(), "depth three needs at most four slots");
				pool.created();
				slot = new Slot(64);
				all.add(slot);
			}
			assertTrue(slot.fence <= completed, "slot reused while submit " + slot.fence + " may still read it");
			slot.fence = submit;
			pool.retire(slot);
		}
		assertTrue(all.size() <= SubmitDepth.MAX + 1, "pool grew to " + all.size());
		assertNotNull(all.get(0));
	}

	@Test
	void trimDestroysOnlyFreeSlots() {
		RetiringPool<Slot> pool = pool(4);
		Slot free = new Slot(64);
		Slot busy = new Slot(64);
		pool.created();
		pool.created();
		free.fence = 1L;
		busy.fence = 9L;
		pool.retire(free);
		pool.retire(busy);
		completed = 1L;
		pool.trimFree();
		assertTrue(free.destroyed);
		assertFalse(busy.destroyed);
		assertEquals(1, pool.live());
	}

	@Test
	void bestFitPrefersLeastWasteAndRecentTies() {
		RetiringPool<Slot> pool = pool(4);
		Slot oldestMid = new Slot(128);
		Slot newestMid = new Slot(128);
		Slot large = new Slot(256);
		Slot exact = new Slot(64);
		for (Slot slot : List.of(oldestMid, newestMid, large)) {
			pool.created();
			pool.retire(slot);
			pool.poll();
		}
		assertSame(newestMid, pool.acquire(s -> s.size >= 64, s -> s.size - 64L),
			"Smallest waste beats LIFO large slot; ties prefer most recently recycled");
		assertSame(oldestMid, pool.acquire(s -> s.size >= 64, s -> s.size - 64L));
		pool.created();
		pool.retire(exact);
		assertSame(exact, pool.acquire(s -> s.size >= 64, s -> s.size - 64L),
			"Zero waste returns exact fit immediately");
		assertSame(large, pool.acquire(s -> s.size >= 64, null),
			"Null waste keeps first-fit behavior");
	}
}
