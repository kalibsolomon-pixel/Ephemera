package com.ephemera.core.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class SmoothWaterVisionMathTest {
	private static float vanillaFormula(int ticks) {
		if (ticks >= 600) {
			return 1.0f;
		}
		float fast = Math.max(0.0f, Math.min(1.0f, ticks / 100.0f));
		float slow = ticks < 100 ? 0.0f : Math.max(0.0f, Math.min(1.0f, (ticks - 100.0f) / 500.0f));
		return fast * 0.6f + slow * (1.0f - 0.6f);
	}

	@Test
	void matchesVanillaExactlyAtFullTickForAllSteps() {
		for (int t = 0; t <= 620; t++) {
			float expected = vanillaFormula(t);
			float actual = SmoothWaterVisionMath.compute(Math.max(0, t - 1), t, 1.0f);
			assertEquals(expected, actual, 1e-6f, "Mismatch at tick " + t);
		}
	}

	@Test
	void advancesContinuouslyAndMonotonicallyAcrossSubTicks() {
		float prev = -1.0f;
		for (int t = 0; t < 120; t++) {
			for (int sub = 0; sub < 8; sub++) {
				float pt = sub / 8.0f;
				float val = SmoothWaterVisionMath.compute(t, t + 1, pt);
				assertTrue(val >= prev, "Water vision regressed at t=" + t + " pt=" + pt);
				prev = val;
			}
		}
		assertTrue(SmoothWaterVisionMath.compute(0, 1, 0.5f) > 0.0f);
		assertTrue(SmoothWaterVisionMath.compute(0, 1, 0.5f) < SmoothWaterVisionMath.compute(0, 1, 1.0f));
	}

	@Test
	void handlesNonFiniteAndClampedBounds() {
		assertEquals(0.0f, SmoothWaterVisionMath.compute(0, 0, 0.5f));
		assertEquals(1.0f, SmoothWaterVisionMath.compute(600, 600, 0.5f));
		assertEquals(vanillaFormula(50), SmoothWaterVisionMath.compute(49, 50, Float.NaN), 1e-6f);
		assertEquals(vanillaFormula(49), SmoothWaterVisionMath.compute(49, 50, -0.5f), 1e-6f);
		assertEquals(vanillaFormula(50), SmoothWaterVisionMath.compute(49, 50, 2.0f), 1e-6f);
	}
}
