package com.ephemera.core.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DynamicLightGridTest {
	@Test
	void retainedLightsFollowTheNextTickAcrossCellBoundaries() {
		for (int n : new int[]{0, 20}) {
			DynamicLightGrid grid = new DynamicLightGrid(32);
			for (int i = 0; i < n; i++) grid.add(100 + i, 0, 0, 4);
			int slot = grid.insert(12, 0, 0, 4, 0, 0, 14, 1);
			float before = grid.lightAt(16, 0, 0, 0.99f);
			grid.updateMotion(slot, 16, 0, 0, 4, 0, 0);
			assertEquals(before, grid.lightAt(16, 0, 0, 0.01f), 1e-5f);
			assertEquals(14, grid.lightAt(18, 0, 0, 0.5f));
			grid.updateMotion(slot, -64, 0, 0, 0, 0, 0);
			assertEquals(0, grid.lightAt(18, 0, 0));
			assertEquals(14, grid.lightAt(-64, 0, 0));
		}
	}

	@Test
	void movingLightReachIncludesItsStartEvenForLargeSteps() {
		DynamicLightGrid grid = new DynamicLightGrid(20);
		for (int i = 0; i < 19; i++) grid.add(100 + i, 0, 0, 3);
		int slot = grid.insert(0, 0, 0, 32, 0, 0, 8, 20);
		assertEquals(8, grid.lightAt(0, 0, 0, 0));
		assertEquals(8, grid.lightAt(16, 0, 0, 0.5f));
		assertEquals(-1, grid.insert(0, 0, 0, 0, 0, 0, 15, 21));
		assertEquals(slot, grid.insert(-2, 0, 0, -16, 0, 0, 2.5f, 1));
		assertEquals(2.5f, grid.lightAt(-6, 0, 0, 0.25f));
		assertEquals(0, grid.lightAt(32, 0, 0));
	}

	@Test
	void emptyGridReturnsZero() {
		DynamicLightGrid grid = new DynamicLightGrid(8);
		assertTrue(grid.isEmpty());
		assertEquals(0.0f, grid.lightAt(0, 0, 0));
	}

	@Test
	void falloffPeaksAtSourceAndVanishesAtReach() {
		assertEquals(14.0f, DynamicLightGrid.falloff(0.0, 14), 1e-5f);
		assertEquals(0.0f, DynamicLightGrid.falloff(14.0 * 14.0, 14), 1e-6f);
		assertEquals(0.0f, DynamicLightGrid.falloff(400.0, 14));
		assertEquals(0.0f, DynamicLightGrid.falloff(0.0, 0));
	}

	@Test
	void falloffIsQuadraticAndMonotonic() {
		// halfway to the edge: L * (1 - 0.5)^2
		assertEquals(14.0f * 0.25f, DynamicLightGrid.falloff(49.0, 14), 1e-5f);
		float prev = Float.MAX_VALUE;
		for (int i = 0; i <= 140; i++) {
			double d = i / 10.0;
			float v = DynamicLightGrid.falloff(d * d, 14);
			assertTrue(v <= prev + 1e-6f, "monotonic at d=" + d);
			prev = v;
		}
	}

	@Test
	void lookupFindsNearbyEmitterAndIgnoresFarOnes() {
		DynamicLightGrid grid = new DynamicLightGrid(8);
		assertTrue(grid.add(10.5, 64.0, 10.5, 14));
		assertEquals(14.0f, grid.lightAt(10.5, 64.0, 10.5), 1e-5f);
		assertTrue(grid.lightAt(13.5, 64.0, 10.5) > 0.0f);
		assertEquals(0.0f, grid.lightAt(60.0, 64.0, 10.5));
		assertEquals(0.0f, grid.lightAt(10.5, 100.0, 10.5));
	}

	@Test
	void lookupCrossesCellBoundariesAndNegativeCoordinates() {
		DynamicLightGrid grid = new DynamicLightGrid(8);
		grid.add(-0.5, -0.5, -0.5, 15);
		// 1 block away, across the cell boundary at 0
		assertEquals(DynamicLightGrid.falloff(1.0, 15), grid.lightAt(0.5, -0.5, -0.5), 1e-5f);
		grid.clear();
		grid.add(15.9, 5.0, 5.0, 15);
		assertEquals(DynamicLightGrid.falloff(0.04, 15), grid.lightAt(16.1, 5.0, 5.0), 1e-4f);
	}

	@Test
	void strongestEmitterWinsAndSharedCellsAreChained() {
		DynamicLightGrid grid = new DynamicLightGrid(8);
		grid.add(1.0, 1.0, 1.0, 5);
		grid.add(2.0, 1.0, 1.0, 15);
		grid.add(3.0, 1.0, 1.0, 8);
		float expected = DynamicLightGrid.falloff(0.0, 15);
		assertEquals(expected, grid.lightAt(2.0, 1.0, 1.0), 1e-5f);
	}

	@Test
	void capacityAndLevelValidation() {
		DynamicLightGrid grid = new DynamicLightGrid(2);
		assertFalse(grid.add(0, 0, 0, 0));
		assertFalse(grid.add(0, 0, 0, -4));
		assertTrue(grid.add(0, 0, 0, 40)); // clamped to 15
		assertTrue(grid.add(1, 0, 0, 3));
		assertFalse(grid.add(2, 0, 0, 3));
		assertEquals(2, grid.size());
		assertEquals(15.0f, grid.lightAt(0, 0, 0), 1e-5f);
	}

	@Test
	void clearResetsEverything() {
		DynamicLightGrid grid = new DynamicLightGrid(4);
		grid.add(0, 0, 0, 15);
		grid.clear();
		assertTrue(grid.isEmpty());
		assertEquals(0.0f, grid.lightAt(0, 0, 0));
		assertTrue(grid.add(5, 5, 5, 10));
		assertTrue(grid.lightAt(5, 5, 5) > 9.9f);
	}

	@Test
	void manyEmittersAcrossDistinctCellsStayQueryable() {
		DynamicLightGrid grid = new DynamicLightGrid(256);
		for (int i = 0; i < 256; i++) {
			grid.add(i * 40.0, 70.0, (i % 7) * 40.0, 12);
		}
		for (int i = 0; i < 256; i++) {
			assertEquals(12.0f, grid.lightAt(i * 40.0, 70.0, (i % 7) * 40.0), 1e-5f, "emitter " + i);
		}
		assertEquals(0.0f, grid.lightAt(20.0, 200.0, 20.0));
	}

	@Test
	void prioritizedInsertEvictsFarthestWhenFull() {
		DynamicLightGrid grid = new DynamicLightGrid(4);
		assertTrue(grid.addPrioritized(100.0, 0.0, 0.0, 15, 100.0 * 100.0));
		assertTrue(grid.addPrioritized(80.0, 0.0, 0.0, 15, 80.0 * 80.0));
		assertTrue(grid.addPrioritized(60.0, 0.0, 0.0, 15, 60.0 * 60.0));
		assertTrue(grid.addPrioritized(40.0, 0.0, 0.0, 15, 40.0 * 40.0));
		// Farther than all 4 -> rejected
		assertFalse(grid.addPrioritized(120.0, 0.0, 0.0, 15, 120.0 * 120.0));
		// Much closer -> evicts the 100.0 emitter and rebuilds spatial hash accurately
		assertTrue(grid.addPrioritized(5.0, 0.0, 0.0, 14, 25.0));
		assertEquals(4, grid.size());
		assertEquals(14.0f, grid.lightAt(5.0, 0.0, 0.0), 1e-5f);
		assertEquals(0.0f, grid.lightAt(100.0, 0.0, 0.0), 1e-5f);
		assertEquals(15.0f, grid.lightAt(40.0, 0.0, 0.0), 1e-5f);
	}

	@Test
	void velocityInterpolationGlidesAcrossPartialTicksInBothLinearAndHashPaths() {
		// Small count (linear scan path)
		DynamicLightGrid small = new DynamicLightGrid(32);
		assertTrue(small.addPrioritized(0.0, 64.0, 0.0, 2.0, 0.0, 0.0, 14, 1.0));
		assertEquals(14.0f, small.lightAt(0.0, 64.0, 0.0, 0.0f), 1e-5f);
		assertEquals(14.0f, small.lightAt(1.0, 64.0, 0.0, 0.5f), 1e-5f);
		assertEquals(14.0f, small.lightAt(2.0, 64.0, 0.0, 1.0f), 1e-5f);
		assertTrue(small.lightAt(1.0, 64.0, 0.0, 0.5f) > small.lightAt(1.0, 64.0, 0.0, 0.0f));

		// Large count (spatial hash path > 16 emitters), moving across cell boundary 15 -> 17
		DynamicLightGrid large = new DynamicLightGrid(64);
		for (int i = 0; i < 20; i++) {
			large.addPrioritized(100.0 + i * 20.0, 64.0, 0.0, 0.0, 0.0, 0.0, 10, 10_000.0 + i);
		}
		large.addPrioritized(15.0, 64.0, 0.0, 2.0, 0.0, 0.0, 14, 1.0);
		assertEquals(14.0f, large.lightAt(15.0, 64.0, 0.0, 0.0f), 1e-5f);
		assertEquals(14.0f, large.lightAt(16.0, 64.0, 0.0, 0.5f), 1e-5f);
		assertEquals(14.0f, large.lightAt(17.0, 64.0, 0.0, 1.0f), 1e-5f);
		// Outside AABB fast-reject returns 0
		assertEquals(0.0f, large.lightAt(-50.0, 64.0, 0.0, 0.5f));
	}

	@Test
	void fractionalFloatLevelsSmoothlyFadeAcrossLinearAndHashPaths() {
		DynamicLightGrid small = new DynamicLightGrid(16);
		assertFalse(small.add(0.0, 0.0, 0.0, 0.0f));
		assertFalse(small.add(0.0, 0.0, 0.0, Float.NaN));
		assertTrue(small.add(0.0, 0.0, 0.0, 7.25f));
		assertEquals(7.25f, small.lightAt(0.0, 0.0, 0.0), 1e-5f);
		// Halfway to reach (d = 3.625): L * 0.25
		assertEquals(7.25f * 0.25f, small.lightAt(3.625, 0.0, 0.0), 1e-4f);
		assertEquals(0.0f, small.lightAt(7.25, 0.0, 0.0), 1e-6f);

		// Hash path (> 16 emitters) with fractional level and velocity
		DynamicLightGrid large = new DynamicLightGrid(64);
		for (int i = 0; i < 20; i++) {
			assertTrue(large.addPrioritized(200.0 + i * 20.0, 0.0, 0.0, 0.0, 0.0, 0.0, 5.5f, 40_000.0 + i));
		}
		assertTrue(large.addPrioritized(10.0, 0.0, 0.0, 1.0, 0.0, 0.0, 6.4f, 100.0));
		assertEquals(6.4f, large.lightAt(10.5, 0.0, 0.0, 0.5f), 1e-5f);
		assertEquals(5.5f, large.lightAt(200.0, 0.0, 0.0, 0.5f), 1e-5f);
	}
}
