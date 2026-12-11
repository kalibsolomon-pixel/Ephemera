package com.ephemera.core.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CameraZoomSmoothingTest {
	@Test
	void snapsInwardImmediatelyOnObstacleCollision() {
		// Moving closer to the player must ALWAYS snap to clippedDistance so camera never clips geometry.
		assertEquals(1.2f, CameraZoomSmoothing.step(4.0f, 1.2f, 0.008f));
		assertEquals(0.0f, CameraZoomSmoothing.step(4.0f, 0.0f, 0.016f));
		assertEquals(2.5f, CameraZoomSmoothing.step(2.5f, 2.5f, 0.016f));
	}

	@Test
	void easesOutwardSmoothlyAndReachesExactTarget() {
		float cur = 1.0f;
		float target = 4.0f;
		float prev = cur;
		for (int i = 0; i < 60; i++) {
			cur = CameraZoomSmoothing.step(cur, target, 1.0f / 60.0f);
			assertTrue(cur >= prev && cur <= target, "monotonic ease-out at frame " + i);
			prev = cur;
		}
		assertEquals(target, cur, "must settle to exact vanilla zoom within 1 second");
	}

	@Test
	void snapsOnUninitializedLongGapAndPreservesOnZeroDelta() {
		assertEquals(4.0f, CameraZoomSmoothing.step(-1.0f, 4.0f, 0.016f));
		assertEquals(4.0f, CameraZoomSmoothing.step(Float.NaN, 4.0f, 0.016f));
		assertEquals(4.0f, CameraZoomSmoothing.step(1.0f, 4.0f, CameraZoomSmoothing.MAX_DT_SECONDS));
		assertEquals(1.5f, CameraZoomSmoothing.step(1.5f, 4.0f, 0.0f));
		assertEquals(1.5f, CameraZoomSmoothing.step(1.5f, 4.0f, -0.01f));
	}
}
