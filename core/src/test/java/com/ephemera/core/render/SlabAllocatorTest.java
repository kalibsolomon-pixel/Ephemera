package com.ephemera.core.render;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** {@link StagingSlabs}: pinned slabs never block the others, and reuse waits for the GPU. */
final class SlabAllocatorTest {
	private static final long SLAB = 1024;

	@Test
	void fillsASlabThenMovesOnAndAlignsWithinIt() {
		StagingSlabs slabs = new StagingSlabs(SLAB, 2, 4);
		assertEquals(0, slabs.allocate(100, 16, 1, 0, false));
		assertEquals(112, slabs.allocate(16, 16, 1, 0, false));
		long next = slabs.allocate(1000, 16, 1, 0, false);
		assertEquals(SLAB, next, "too big for the rest of slab 0");
		assertEquals(1, slabs.slabOf(next));
		assertEquals(0, slabs.localOffset(next));
		assertEquals(StagingSlabs.INVALID, slabs.allocate(SLAB + 1, 16, 1, 0, false));
	}

	@Test
	void pinnedSlabNeverBlocksTheOthers() {
		StagingSlabs slabs = new StagingSlabs(SLAB, 2, 3);
		long pinned = slabs.allocate(SLAB, 16, 1, 0, true);
		assertEquals(0, slabs.slabOf(pinned));
		// Everything later completes, but slab 0 keeps an open reservation.
		for (int round = 0; round < 10; round++) {
			long a = slabs.allocate(SLAB, 16, 2 + round, 1 + round, false);
			assertNotEquals(0, slabs.slabOf(a), "round " + round);
		}
		slabs.release(pinned);
		assertTrue(slabs.reusable(0, 100));
	}

	@Test
	void reuseWaitsForTheSubmitThatReadTheSlab() {
		StagingSlabs slabs = new StagingSlabs(SLAB, 1, 2);
		long a = slabs.allocate(SLAB, 16, 5, 0, false);
		long b = slabs.allocate(SLAB, 16, 6, 0, false);
		assertEquals(1, slabs.slabOf(b));
		assertEquals(2, slabs.slabCount());
		assertEquals(StagingSlabs.INVALID, slabs.allocate(SLAB, 16, 7, 4, false), "submit 5 still reads slab 0");
		long c = slabs.allocate(SLAB, 16, 7, 5, false);
		assertEquals(slabs.slabOf(a), slabs.slabOf(c));
	}

	@Test
	void aLateCopyExtendsTheSlabsLifetime() {
		StagingSlabs slabs = new StagingSlabs(SLAB, 1, 2);
		long tracked = slabs.allocate(SLAB, 16, 1, 0, true);
		slabs.allocate(SLAB, 16, 1, 0, false);
		slabs.touch(tracked, 9);
		slabs.release(tracked);
		assertFalse(slabs.reusable(0, 8));
		assertTrue(slabs.reusable(0, 9));
		assertEquals(1, slabs.slabOf(slabs.allocate(SLAB, 16, 10, 8, false)), "only slab 1 is free");
		assertEquals(0, slabs.slabOf(slabs.allocate(SLAB, 16, 10, 9, false)));
	}

	@Test
	void growsOneSlabAtATimeAndTrimsIdleOnesFromTheTop() {
		StagingSlabs slabs = new StagingSlabs(SLAB, 2, 4);
		for (int i = 0; i < 4; i++) {
			slabs.allocate(SLAB, 16, 1, 0, false);
		}
		assertEquals(4, slabs.slabCount());
		assertEquals(StagingSlabs.INVALID, slabs.allocate(SLAB, 16, 1, 0, false));
		assertEquals(4, slabs.trimIdle(1), "every slab was used since the last trim");
		// Slab 3 is current; nothing else is used before the next trim.
		assertEquals(4, slabs.trimIdle(1), "the current slab is never trimmed");
		assertEquals(0, slabs.slabOf(slabs.allocate(SLAB, 16, 2, 1, false)), "the oldest finished slab is reused");
		assertEquals(1, slabs.slabOf(slabs.allocate(16, 16, 2, 1, false)));
		assertEquals(2, slabs.trimIdle(2), "idle slabs above the minimum are freed, highest first");
		assertEquals(2, slabs.slabOf(slabs.allocate(SLAB, 16, 3, 1, false)), "slab 0 is still read by submit 2");
	}

	@Test
	void resetForgetsEveryReservation() {
		StagingSlabs slabs = new StagingSlabs(SLAB, 2, 2);
		long a = slabs.allocate(SLAB, 16, 50, 0, true);
		slabs.allocate(SLAB, 16, 50, 0, true);
		assertEquals(StagingSlabs.INVALID, slabs.allocate(16, 16, 51, 49, false));
		slabs.reset();
		assertEquals(0, slabs.liveReservations(slabs.slabOf(a)));
		assertEquals(0, slabs.allocate(16, 16, 52, 0, false));
	}
}
