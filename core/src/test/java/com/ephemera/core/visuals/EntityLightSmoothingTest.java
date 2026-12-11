package com.ephemera.core.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class EntityLightSmoothingTest {
	@Test
	void snapsOnUninitializedNonFiniteAndLongGaps() {
		assertEquals(192.0f, EntityLightSmoothing.step(-1.0f, 192.0f, 0.016f));
		assertEquals(192.0f, EntityLightSmoothing.step(Float.NaN, 192.0f, 0.016f));
		assertEquals(240.0f, EntityLightSmoothing.step(0.0f, 240.0f, EntityLightSmoothing.MAX_DT_SECONDS));
		assertEquals(240.0f, EntityLightSmoothing.step(0.0f, 300.0f, 1.0f));
		assertEquals(0.0f, EntityLightSmoothing.step(120.0f, -10.0f, 1.0f));
	}

	@Test
	void sameFrameZeroDeltaPreservesCurrentWithoutDoubleStepping() {
		assertEquals(80.0f, EntityLightSmoothing.step(80.0f, 240.0f, 0.0f));
		assertEquals(80.0f, EntityLightSmoothing.step(80.0f, 240.0f, -0.01f));
	}

	@Test
	void convergesMonotonicallyAndSnapsToExactTarget() {
		float cur = 0.0f;
		float target = 240.0f;
		float prev = cur;
		for (int i = 0; i < 60; i++) {
			cur = EntityLightSmoothing.step(cur, target, 1.0f / 60.0f);
			assertTrue(cur >= prev && cur <= target, "monotonic rise at step " + i);
			prev = cur;
		}
		assertEquals(target, cur, "must snap to exact target within 1 second");

		// Reverse direction (entering dark cave from daylight)
		prev = cur;
		for (int i = 0; i < 60; i++) {
			cur = EntityLightSmoothing.step(cur, 0.0f, 1.0f / 60.0f);
			assertTrue(cur <= prev && cur >= 0.0f, "monotonic fall at step " + i);
			prev = cur;
		}
		assertEquals(0.0f, cur, "must snap to exact 0 within 1 second");
	}
}
