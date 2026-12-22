package com.ephemera.core.terrain;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SectionHintsTest {
	@Test void everyCellAndWordBoundaryIsIndependent() {
		var hints = new SectionHints();
		for (int i = 0; i < 4096; i++) hints.mark(i, i % 7 == 0 ? SectionHints.MAY_WORK
			: (i & 1) == 0 ? SectionHints.EMPTY : SectionHints.FULL);
		for (int i = 0; i < 4096; i++) {
			int x = i & 15, z = i >> 4 & 15, y = i >> 8;
			assertEquals(i % 7 == 0, hints.needsTick(x - 16, y - 64, z + 32));
			assertEquals(i % 7 == 0 ? 0 : (i & 1) == 0 ? SectionHints.EMPTY : SectionHints.FULL,
				hints.collision(x, y, z));
		}
	}

	@Test void staleWorkerCannotReplaceNewerRevisionAndReloadHidesOldHints() {
		var slot = new SectionHints.Slot();
		long old = slot.revision();
		assertTrue(slot.publish(old, 4, new SectionHints()));
		assertNull(slot.get(5));
		slot.invalidate();
		assertNull(slot.get(4));
		var next = new SectionHints();
		assertTrue(slot.publish(slot.revision(), 5, next));
		assertFalse(slot.publish(old, 4, new SectionHints()));
		assertFalse(slot.publish(slot.revision(), 4, new SectionHints()));
		assertSame(next, slot.get(5));
	}

	@Test void uniformHintsIncludeFirstAndLastCells() {
		var hints = new SectionHints();
		hints.fill(SectionHints.FULL | SectionHints.MAY_WORK);
		assertTrue(hints.needsTick(0, 0, 0));
		assertTrue(hints.needsTick(15, 15, 15));
		assertEquals(SectionHints.FULL, hints.collision(15, 15, 15));
		hints.fill(SectionHints.EMPTY);
		assertFalse(hints.needsTick(15, 15, 15));
		assertEquals(SectionHints.EMPTY, hints.collision(0, 0, 0));
	}

	@Test void boundTickingCacheOnlyTrustsImmutableValiditySets() {
		assertTrue(BlockValidity.stable(Set.of("a")));
		assertTrue(BlockValidity.stable(Set.of("a", "b", "c")));
		var mutable = new HashSet<>(Set.of("a"));
		assertFalse(BlockValidity.stable(mutable));
		assertFalse(BlockValidity.stable(Collections.unmodifiableSet(mutable)));
		assertFalse(BlockValidity.stable(null));
	}

	@Test void uniformRowsRetainNeighbourBordersAcrossAllSixFaces() {
		var scalar = new BitmaskFaceCuller();
		var cached = new BitmaskFaceCuller();
		BitmaskFaceCuller.MaskSource source = new BitmaskFaceCuller.MaskSource() {
			public int faceMask(int x, int y, int z) {
				return x < 0 || x > 15 ? (y * 13 + z * 5 + x) & 63 : uniformRowMask(y, z);
			}
			public int uniformRowMask(int y, int z) {
				return y == -1 || z == 16 ? 0 : y == 16 || z == -1 ? 9 : 63;
			}
		};
		BitmaskFaceCuller.MaskSource plain = source::faceMask;
		for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
			assertEquals(scalar.isBuried(x, y, z, plain), cached.isBuried(x, y, z, source));
			assertEquals(scalar.occludedFaces(x, y, z), cached.occludedFaces(x, y, z));
		}
	}
}
