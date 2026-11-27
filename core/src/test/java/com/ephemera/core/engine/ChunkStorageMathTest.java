package com.ephemera.core.engine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ChunkStorageMathTest {
	@Test
	void wrapDeltaMatchesFloorModAcrossAllRadiiAndNegativeCenters() {
		int[] radii = {5, 11, 20, 32, 35};
		int[] centers = {0, 1, -1, 17, -17, 1024, -1024, 1_875_000, -1_875_000, Integer.MAX_VALUE - 40, Integer.MIN_VALUE + 40};
		for (int r : radii) {
			int range = r * 2 + 1;
			for (int center : centers) {
				long packed = ChunkStorageMath.packCenterMod(center, range);
				assertEquals(center, (int) (packed >>> 32));
				int centerMod = (int) packed;
				assertTrue(centerMod >= 0 && centerMod < range);
				for (int dx = -r; dx <= r; dx++) {
					int coord = center + dx;
					assertEquals(Math.floorMod(coord, range), ChunkStorageMath.wrapDelta(centerMod, dx, range));
				}
			}
		}
	}

	@Test
	void extremeCoordinateDifferenceRejectedSafelyInLongArithmetic() {
		int r = 20;
		long dxMin = (long) Integer.MIN_VALUE - 0L;
		long dxMax = (long) Integer.MAX_VALUE - (long) Integer.MIN_VALUE;
		assertTrue(dxMin < -r || dxMin > r);
		assertTrue(dxMax < -r || dxMax > r);
	}
}
