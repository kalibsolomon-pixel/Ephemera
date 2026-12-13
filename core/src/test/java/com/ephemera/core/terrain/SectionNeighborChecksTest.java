package com.ephemera.core.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SectionNeighborChecksTest {
	@Test
	void blockedEdgeOnlyNeedsOneProbeUntilTheNeighborLoads() {
		int[] calls = {0};
		var checks = new SectionNeighborChecks<Boolean, Boolean>(1, (loaded, lit, x, z, stamp) -> {
			calls[0]++;
			return x != 1 || z != 1 || (loaded && lit);
		});
		assertFalse(checks.allReady(0, 0, 0, false, false, 1));
		assertEquals(8, calls[0]);
		for (int frame = 2; frame <= 101; frame++) {
			assertFalse(checks.allReady(0, 0, 0, frame >= 50, false, frame));
		}
		assertEquals(108, calls[0]);
		assertTrue(checks.allReady(0, 0, 0, true, true, 102));
		assertEquals(116, calls[0]);
	}

	@Test
	void everyHintChecksTheFullNeighborhoodOnSlotReuse() {
		for (int missing = 0; missing < 9; missing++) {
			if (missing == 4) continue;
			int[] visits = new int[9];
			var checks = new SectionNeighborChecks<Integer, Integer>(1, (origin, absent, x, z, stamp) -> {
				int index = (z - origin + 1) * 3 + x - origin + 1;
				if (stamp == 2) visits[index]++;
				return index != absent;
			});
			assertFalse(checks.allReady(0, -17, -17, -17, missing, 1));
			assertTrue(checks.allReady(0, 15, 15, 15, -1, 2));
			assertArrayEquals(new int[]{1, 1, 1, 1, 0, 1, 1, 1, 1}, visits);
			assertFalse(checks.allReady(0, 15, 15, 15, 3, 3));
		}
	}
}
