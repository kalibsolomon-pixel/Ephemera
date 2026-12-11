package com.ephemera.core.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CameraEyeHeightSmoothingTest {
	@Test
	void matchesVanillaFiftyPercentDecayPerTick() {
		// One 50 ms tick in a single step or split across 10 sub-frames (200 FPS) must both decay by 50%.
		float start = 1.62f;
		float target = 1.27f; // sneaking
		float expectedAfterOneTick = start + (target - start) * 0.5f;

		assertEquals(expectedAfterOneTick, CameraEyeHeightSmoothing.step(start, target, 0.05f), 1e-5f);

		float multi = start;
		for (int i = 0; i < 10; i++) {
			multi = CameraEyeHeightSmoothing.step(multi, target, 0.005f);
		}
		assertEquals(expectedAfterOneTick, multi, 1e-4f);
	}

	@Test
	void isFrameRateIndependentAndMonotonic() {
		float a = 1.62f;
		float b = 1.62f;
		float target = 0.40f; // swimming
		// 60 FPS for 0.1s (6 frames) vs 240 FPS for 0.1s (24 frames)
		for (int i = 0; i < 6; i++) {
			float next = CameraEyeHeightSmoothing.step(a, target, 1.0f / 60.0f);
			assertTrue(next <= a && next >= target);
			a = next;
		}
		for (int i = 0; i < 24; i++) {
			float next = CameraEyeHeightSmoothing.step(b, target, 1.0f / 240.0f);
			assertTrue(next <= b && next >= target);
			b = next;
		}
		assertEquals(a, b, 1e-4f);
	}

	@Test
	void handlesZeroDtPauseNonFiniteAndSettlesCleanly() {
		assertEquals(1.50f, CameraEyeHeightSmoothing.step(1.50f, 1.27f, 0.0f));
		assertEquals(1.50f, CameraEyeHeightSmoothing.step(1.50f, 1.27f, -0.1f));
		assertEquals(1.50f, CameraEyeHeightSmoothing.step(1.50f, 1.27f, Float.NaN));
		assertEquals(1.27f, CameraEyeHeightSmoothing.step(Float.NaN, 1.27f, 0.016f));

		float v = 1.62f;
		for (int i = 0; i < 200; i++) {
			v = CameraEyeHeightSmoothing.step(v, 1.27f, 1.0f / 144.0f);
		}
		assertEquals(1.27f, v, "Must snap cleanly to exact target");
	}
}
