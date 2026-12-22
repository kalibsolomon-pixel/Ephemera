package com.ephemera.core.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DynamicLightFadesTest {
	private final DynamicLightFades fades = new DynamicLightFades(20);
	private final DynamicLightGrid grid = new DynamicLightGrid(20);
	private final int[] ids = new int[20];

	private void insert(int id, int target, double x) {
		float peak = fades.track(id, target);
		int slot = grid.insert(x, 0, 0, 0, 0, 0, peak, x * x);
		if (slot >= 0) ids[slot] = id;
	}

	@Test
	void fourFramesInsideOneDiscoveryIntervalHaveFourDistinctLightLevels() {
		fades.beginScan(0.05f);
		insert(3, 15, 0);
		fades.bind(grid, ids);
		assertEquals(0, grid.lightAt(0, 0, 0));
		for (int i = 1; i <= 4; i++) {
			float dt = i / 240f;
			fades.sample(grid, dt);
			assertEquals(HeldWorldLightMath.smoothLevel(0, 15, dt), grid.lightAt(0, 0, 0), 1e-5);
		}
	}

	@Test
	void changingTargetStartsFromTheBrightnessAlreadyReached() {
		fades.beginScan(0.05f);
		insert(7, 14, 0);
		fades.bind(grid, ids);
		fades.sample(grid, 0.05f);
		float previous = grid.lightAt(0, 0, 0);
		grid.clear();
		fades.beginScan(0.05f);
		insert(7, 0, 0);
		fades.bind(grid, ids);
		assertEquals(previous, grid.lightAt(0, 0, 0), 1e-5);
		fades.sample(grid, 0.01f);
		assertEquals(HeldWorldLightMath.smoothLevel(previous, 0, 0.01f), grid.lightAt(0, 0, 0), 1e-5);
		fades.sample(grid, 0.5f);
		assertEquals(0, grid.lightAt(0, 0, 0));
	}

	@Test
	void replacementAndMotionKeepTheNewLightsReachAcrossHashCells() {
		fades.beginScan(0.05f);
		for (int i = 1; i <= 20; i++) insert(i, 2, 100 + i);
		insert(21, 15, 1);
		fades.bind(grid, ids);
		grid.updateMotion(19, 15, 0, 0, 1, 0, 0);
		assertEquals(0, grid.lightAt(16, 0, 0));
		fades.sample(grid, 0.5f);
		assertEquals(15, grid.lightAt(16, 0, 0));
		assertEquals(DynamicLightGrid.falloff(100, 15), grid.lightAt(6, 0, 0), 1e-5);
	}

	@Test
	void boundsModdedLightLevelsAndKeepsTheFadeAfterALongFrame() {
		fades.beginScan(0.05f);
		insert(5, 32, 0);
		fades.bind(grid, ids);
		fades.sample(grid, 0.1f);
		assertEquals(HeldWorldLightMath.smoothLevel(0, 15, 0.1f), grid.lightAt(0, 0, 0), 1e-5);
		fades.sample(grid, 0.5f);
		assertEquals(15, grid.lightAt(0, 0, 0));
		grid.clear();
		fades.beginScan(0.7f);
		assertEquals(0, fades.track(5, -1));
	}

	@Test
	void worldChangeDoesNotCarryLightAcrossReusedEntityIds() {
		fades.beginScan(1);
		insert(12, 15, 0);
		fades.bind(grid, ids);
		assertEquals(15, grid.lightAt(0, 0, 0));
		fades.clear();
		grid.clear();
		fades.beginScan(0.05f);
		assertEquals(0, fades.track(12, 0));
	}

	@Test
	void duplicateEntityIdInSingleScanDoesNotClobberNextEntity() {
		fades.beginScan(0.5f);
		assertEquals(10f, fades.track(1, 10));
		assertEquals(12f, fades.track(1, 12));
		assertEquals(6f, fades.track(2, 6));
		grid.clear();
		int s1 = grid.insert(0, 0, 0, 0, 0, 0, 12, 0);
		int s2 = grid.insert(20, 0, 0, 0, 0, 0, 6, 400);
		ids[s1] = 1;
		ids[s2] = 2;
		fades.bind(grid, ids);
		fades.sample(grid, 0.5f);
		assertEquals(12f, grid.lightAt(0, 0, 0), 1e-4f);
		assertEquals(6f, grid.lightAt(20, 0, 0), 1e-4f);
	}
}
