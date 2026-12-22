package com.ephemera.core.culling;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class DrawDistancePolicyTest {
	@Test
	void hidesOnlyBeyondTheLimit() {
		assertFalse(DrawDistancePolicy.hides(32 * 32, 32, 1f));
		assertTrue(DrawDistancePolicy.hides(32.1 * 32.1, 32, 1f));
	}

	@Test
	void largeObjectsReachFurtherAndSmallOnesNeverLess() {
		assertFalse(DrawDistancePolicy.hides(60 * 60, 32, 2f));
		assertTrue(DrawDistancePolicy.hides(65 * 65, 32, 2f));
		assertFalse(DrawDistancePolicy.hides(31 * 31, 32, .1f));
	}

	@Test
	void unknownValuesStayVisible() {
		assertFalse(DrawDistancePolicy.hides(Double.NaN, 32, 1f));
		assertFalse(DrawDistancePolicy.hides(1e9, 32, Float.NaN));
	}

	@Test
	void clampsStoredDistances() {
		assertEquals(8, DrawDistancePolicy.clamp(-3));
		assertEquals(128, DrawDistancePolicy.clamp(4000));
	}
}
