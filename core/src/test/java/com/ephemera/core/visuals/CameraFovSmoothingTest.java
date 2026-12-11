package com.ephemera.core.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CameraFovSmoothingTest {
	@Test
	void matchesVanillaFiftyPercentDecayPerTick() {
		float start = 1.0f;
		float target = 1.15f; // sprinting
		float expected = start + (target - start) * 0.5f;

		assertEquals(expected, CameraFovSmoothing.step(start, target, 0.05f), 1e-5f);

		float multi = start;
		for (int i = 0; i < 10; i++) {
			multi = CameraFovSmoothing.step(multi, target, 0.005f);
		}
		assertEquals(expected, multi, 1e-4f);
	}

	@Test
	void enforcesVanillaClampRangeAndSpyglassZoom() {
		assertEquals(0.1f, CameraFovSmoothing.clamp(0.01f));
		assertEquals(1.5f, CameraFovSmoothing.clamp(3.0f));
		assertEquals(1.0f, CameraFovSmoothing.clamp(Float.NaN));

		// Spyglass zoom (target 0.1f) glides smoothly and settles cleanly to 0.1f
		float v = 1.0f;
		for (int i = 0; i < 200; i++) {
			float next = CameraFovSmoothing.step(v, 0.1f, 1.0f / 144.0f);
			assertTrue(next <= v && next >= 0.1f);
			v = next;
		}
		assertEquals(0.1f, v);
	}

	@Test
	void freezesOnZeroDtAndHandlesNonFinite() {
		assertEquals(1.08f, CameraFovSmoothing.step(1.08f, 1.15f, 0.0f));
		assertEquals(1.08f, CameraFovSmoothing.step(1.08f, 1.15f, -0.05f));
		assertEquals(1.08f, CameraFovSmoothing.step(1.08f, 1.15f, Float.NaN));
		assertEquals(1.15f, CameraFovSmoothing.step(Float.NaN, 1.15f, 0.016f));
	}
}
