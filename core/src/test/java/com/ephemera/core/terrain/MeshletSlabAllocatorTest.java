package com.ephemera.core.terrain;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class MeshletSlabAllocatorTest {
	@Test
	void allocFreeAndCoalesceAllDirections() {
		MeshletSlabAllocator alloc = new MeshletSlabAllocator(100);
		long a = alloc.alloc(20);
		long b = alloc.alloc(30);
		long c = alloc.alloc(50);
		assertEquals(0, MeshletSlabAllocator.offsetOf(a));
		assertEquals(20, MeshletSlabAllocator.countOf(a));
		assertEquals(20, MeshletSlabAllocator.offsetOf(b));
		assertEquals(50, MeshletSlabAllocator.offsetOf(c));
		assertEquals(100, alloc.used());
		assertEquals(0, alloc.freeBlockCount());
		assertEquals(MeshletSlabAllocator.INVALID, alloc.alloc(1));

		// Free left and right first (2 disjoint free blocks), then middle merges both into 1.
		alloc.free(a);
		alloc.free(c);
		assertEquals(2, alloc.freeBlockCount());
		assertEquals(30, alloc.used());
		alloc.free(b);
		assertEquals(1, alloc.freeBlockCount());
		assertEquals(0, alloc.used());

		long whole = alloc.alloc(100);
		assertEquals(0, MeshletSlabAllocator.offsetOf(whole));
		assertEquals(100, MeshletSlabAllocator.countOf(whole));
	}

	@Test
	void growCoalescesWithTrailingFreeBlockAndClearResets() {
		MeshletSlabAllocator alloc = new MeshletSlabAllocator(64);
		long a = alloc.alloc(32);
		assertEquals(1, alloc.freeBlockCount());
		alloc.grow(128);
		assertEquals(128, alloc.capacity());
		assertEquals(1, alloc.freeBlockCount());
		long b = alloc.alloc(96);
		assertNotEquals(MeshletSlabAllocator.INVALID, b);
		assertEquals(32, MeshletSlabAllocator.offsetOf(b));
		assertEquals(128, alloc.used());

		alloc.clear();
		assertEquals(0, alloc.used());
		assertEquals(1, alloc.freeBlockCount());
		assertEquals(128, alloc.capacity());
		assertNotEquals(MeshletSlabAllocator.INVALID, alloc.alloc(128));
		assertEquals(0, MeshletSlabAllocator.offsetOf(a));
	}

	@Test
	void highFragmentationChurnPreservesDisjointRangesAndCoalescesCleanly() {
		int cap = 65_536;
		MeshletSlabAllocator alloc = new MeshletSlabAllocator(cap);
		BitSet occupied = new BitSet(cap);
		List<Long> live = new ArrayList<>();
		Random rng = new Random(0x5EED1234L);

		for (int step = 0; step < 20_000; step++) {
			boolean doAlloc = live.isEmpty() || (live.size() < 400 && rng.nextInt(100) < 58);
			if (doAlloc) {
				int size = 1 + rng.nextInt(256);
				long h = alloc.alloc(size);
				if (h != MeshletSlabAllocator.INVALID) {
					int off = MeshletSlabAllocator.offsetOf(h);
					int cnt = MeshletSlabAllocator.countOf(h);
					assertEquals(size, cnt);
					assertTrue(off >= 0 && off + cnt <= alloc.capacity());
					assertEquals(-1, occupied.nextSetBit(off) >= off + cnt ? -1 : occupied.nextSetBit(off),
						"Overlapping allocation at step " + step);
					occupied.set(off, off + cnt);
					live.add(h);
				}
			} else {
				int idx = rng.nextInt(live.size());
				long h = live.remove(idx);
				int off = MeshletSlabAllocator.offsetOf(h);
				int cnt = MeshletSlabAllocator.countOf(h);
				occupied.clear(off, off + cnt);
				alloc.free(h);
			}
			assertEquals(occupied.cardinality(), alloc.used());
		}

		for (long h : live) {
			alloc.free(h);
		}
		assertEquals(0, alloc.used());
		assertEquals(1, alloc.freeBlockCount());
		assertNotEquals(MeshletSlabAllocator.INVALID, alloc.alloc(cap));
	}
}
