package com.ephemera.core.terrain;

import org.junit.jupiter.api.Test;

import static com.ephemera.core.terrain.DirectionalFaceMask.*;
import static org.junit.jupiter.api.Assertions.*;

class DirectionalFaceMaskTest {
	@Test
	void bucketsFollowDirectionOrdinals() {
		// net.minecraft.core.Direction: DOWN, UP, NORTH, SOUTH, WEST, EAST
		assertEquals(0, DOWN);
		assertEquals(1, UP);
		assertEquals(2, NORTH);
		assertEquals(3, SOUTH);
		assertEquals(4, WEST);
		assertEquals(5, EAST);
		assertEquals(6, UNASSIGNED);
		assertTrue(isPositive(UP) && isPositive(SOUTH) && isPositive(EAST));
		assertFalse(isPositive(DOWN) || isPositive(NORTH) || isPositive(WEST) || isPositive(UNASSIGNED));
		assertEquals(0, axisOf(WEST));
		assertEquals(1, axisOf(UP));
		assertEquals(2, axisOf(SOUTH));
	}

	@Test
	void measuredPlanesTightenTheMask() {
		float inf = Float.POSITIVE_INFINITY;
		// Ground top faces at y=5, nothing else: DOWN/NORTH/... empty.
		float[] planes = {-inf, 5f, -inf, inf, -inf, inf};
		assertTrue(contains(visibleMask(8, 5.2, 8, planes, 0), UP));
		assertFalse(contains(visibleMask(8, 4.9, 8, planes, 0), UP));
		assertTrue(contains(visibleMask(8, 4.9, 8, planes, 0.5), UP));
		// Empty buckets never test visible.
		int mask = visibleMask(8, 8, 8, planes, 1);
		assertEquals((1 << UP) | (1 << UNASSIGNED), mask);
		// Negative-facing bucket uses its highest plane.
		float[] west = {-inf, inf, -inf, inf, 3f, inf};
		assertTrue(contains(visibleMask(2.9, 0, 0, west, 0), WEST));
		assertFalse(contains(visibleMask(3.1, 0, 0, west, 0), WEST));
	}
}
