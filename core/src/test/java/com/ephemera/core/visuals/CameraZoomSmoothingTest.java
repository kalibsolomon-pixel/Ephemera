package com.ephemera.core.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CameraZoomSmoothingTest {
	@Test
	void releasingAWallNeverAcceleratesNearTheEndOfTheMove() {
		for (int fps : new int[]{60, 144, 240, 360, 1000, 2000}) {
			float current = 1.0f;
			float lastStep = Float.POSITIVE_INFINITY;
			for (int frame = 0; frame < fps; frame++) {
				float next = CameraZoomSmoothing.step(current, 4.0f, 1f / fps);
				float step = next - current;
				assertTrue(step >= 0 && step <= lastStep + Math.ulp(next),
					fps + " FPS, frame " + frame + ", step " + lastStep + " to " + step);
				current = next;
				lastStep = step;
			}
			assertEquals(4f, current);
		}
	}

	@Test
	void smallRemainingGapClosesGraduallyEvenAcrossAHitch() {
		float start = 3.9981f;
		float first = CameraZoomSmoothing.step(start, 4f, .004f);
		assertTrue(start < first && first < 4f);
		float second = CameraZoomSmoothing.step(first, 4f, .015f);
		assertEquals(CameraZoomSmoothing.step(start, 4f, .019f), second, Math.ulp(second));
		assertEquals(3f, CameraZoomSmoothing.step(second, 3f, .001f));
	}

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
		assertEquals(1.5f, CameraZoomSmoothing.step(1.5f, 4.0f, Float.NaN));
		assertEquals(1.0f, CameraZoomSmoothing.step(1.5f, 1.0f, 0.0f));
	}
}
