package com.ephemera.core.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class HeldWorldLightMathTest {
	@Test
	void dampedLightCannotSlideIntoTheWallBehindTheProbe() {
		double[] safe = {-0.02, 65.3, -0.4};
		assertTrue(HeldWorldLightMath.dampedOriginBlocked(safe, 0.02, 65.3, -0.4, (x, y, z) -> x >= 0));
		assertFalse(HeldWorldLightMath.dampedOriginBlocked(safe, -0.1, 65.3, -0.4,
			(x, y, z) -> fail("Do not resample the same block")));
		assertFalse(HeldWorldLightMath.dampedOriginBlocked(safe, 0.02, 65.3, -0.4, (x, y, z) -> false));
	}

	@Test
	void clampsRadiusAndStrengthSafely() {
		assertEquals(HeldWorldLightMath.DEFAULT_RADIUS, HeldWorldLightMath.clampRadius(Float.NaN));
		assertEquals(HeldWorldLightMath.DEFAULT_RADIUS, HeldWorldLightMath.clampRadius(0.0f));
		assertEquals(HeldWorldLightMath.MIN_RADIUS, HeldWorldLightMath.clampRadius(1.0f));
		assertEquals(HeldWorldLightMath.MAX_RADIUS, HeldWorldLightMath.clampRadius(40.0f));

		assertEquals(HeldWorldLightMath.DEFAULT_STRENGTH, HeldWorldLightMath.clampStrength(Float.NaN));
		assertEquals(HeldWorldLightMath.MIN_STRENGTH, HeldWorldLightMath.clampStrength(0.05f));
		assertEquals(HeldWorldLightMath.MAX_STRENGTH, HeldWorldLightMath.clampStrength(3.0f));
	}

	@Test
	void smoothLevelInterpolatesAndConverges() {
		float level = 0.0f;
		level = HeldWorldLightMath.smoothLevel(level, 14.0f, 0.016f);
		assertTrue(level > 1.5f && level < 5.0f, "Expected smooth ramp on 16 ms frame, got " + level);
		for (int i = 0; i < 60; i++) {
			level = HeldWorldLightMath.smoothLevel(level, 14.0f, 0.016f);
		}
		assertEquals(14.0f, level, 0.02f);

		// Switching off smoothly decays back to 0.
		float decayed = HeldWorldLightMath.smoothLevel(14.0f, 0.0f, 0.016f);
		assertTrue(decayed > 9.0f && decayed < 13.0f);
		assertEquals(0.0f, HeldWorldLightMath.smoothLevel(14.0f, 0.0f, 0.6f));
	}

	@Test
	void positionDampingIsFrameRateIndependent() {
		assertEquals(0.0, HeldWorldLightMath.dampAlpha(0.0f, HeldWorldLightMath.POSITION_TAU_SECONDS));
		assertEquals(0.0, HeldWorldLightMath.dampAlpha(Float.NaN, HeldWorldLightMath.POSITION_TAU_SECONDS));
		assertEquals(1.0, HeldWorldLightMath.dampAlpha(0.6f, HeldWorldLightMath.POSITION_TAU_SECONDS), "long stalls land on target");
		// One 1/30 s frame covers the same distance as two 1/60 s frames.
		double a30 = HeldWorldLightMath.dampAlpha(1.0f / 30.0f, HeldWorldLightMath.POSITION_TAU_SECONDS);
		double a60 = HeldWorldLightMath.dampAlpha(1.0f / 60.0f, HeldWorldLightMath.POSITION_TAU_SECONDS);
		assertEquals(a30, 1.0 - (1.0 - a60) * (1.0 - a60), 1.0e-6);
		// A 0.44-block hand switch glides over a few frames instead of snapping.
		double offset = 0.0;
		offset += (0.44 - offset) * a60;
		assertTrue(offset > 0.05 && offset < 0.2, "first 60 Hz frame moves part way, got " + offset);
		for (int i = 0; i < 30; i++) {
			offset += (0.44 - offset) * a60;
		}
		assertEquals(0.44, offset, 0.001, "settles within half a second");
	}

	@Test
	void largeJumpsSnapInsteadOfGliding() {
		assertFalse(HeldWorldLightMath.shouldSnap(0.44, 0.0, 0.0));
		assertFalse(HeldWorldLightMath.shouldSnap(2.0, 2.0, 2.0));
		assertTrue(HeldWorldLightMath.shouldSnap(0.0, 4.5, 0.0));
		assertTrue(HeldWorldLightMath.shouldSnap(3.0, 3.0, 3.0));
		assertTrue(HeldWorldLightMath.shouldSnap(Double.NaN, 0.0, 0.0), "non-finite state always snaps");
	}

	@Test
	void wallProbeStepsFromHandToEye() {
		assertEquals(4, HeldWorldLightMath.WALL_PROBE_STEPS);
		assertEquals(1.0, HeldWorldLightMath.wallProbeT(0));
		assertEquals(0.6, HeldWorldLightMath.wallProbeT(1));
		assertEquals(0.25, HeldWorldLightMath.wallProbeT(2));
		assertEquals(0.0, HeldWorldLightMath.wallProbeT(3));

		double[] out = new double[3];
		// Open air: the hand point itself.
		assertEquals(1.0, HeldWorldLightMath.probeWallSafe(0, 1.6, 0, 1.0, 1.36, 0.0, (x, y, z) -> false, out));
		assertArrayEquals(new double[] {1.0, 1.36, 0.0}, out, 1.0e-9);
		// Wall face at x = 0.7: the hand (x=1.0) is inside it, the 0.6 point (x=0.6) is clear.
		assertEquals(0.6, HeldWorldLightMath.probeWallSafe(0, 1.6, 0, 1.0, 1.36, 0.0, (x, y, z) -> x >= 0.7, out));
		assertEquals(0.6, out[0], 1.0e-9);
		assertEquals(1.6 + (1.36 - 1.6) * 0.6, out[1], 1.0e-9);
		// Wall face at x = 0.5: falls through to the 0.25 step.
		assertEquals(0.25, HeldWorldLightMath.probeWallSafe(0, 1.6, 0, 1.0, 1.36, 0.0, (x, y, z) -> x >= 0.5, out));
		assertEquals(0.25, out[0], 1.0e-9);
		// Everything solid (e.g. suffocating): the eye, which is never probed.
		int[] probes = {0};
		assertEquals(0.0, HeldWorldLightMath.probeWallSafe(5, 6, 7, 6, 5.76, 7, (x, y, z) -> {
			probes[0]++;
			return true;
		}, out));
		assertArrayEquals(new double[] {5, 6, 7}, out, 1.0e-9);
		assertEquals(3, probes[0], "eye fallback needs no probe");
	}

	@Test
	void quadraticFalloffMatchesShortCaveRadiusAndZeroesAtCutoff() {
		float torchRadius = HeldWorldLightMath.effectiveRadius(14.0f, 8.5f);
		float redstoneRadius = HeldWorldLightMath.effectiveRadius(7.0f, 8.5f);
		assertTrue(torchRadius > redstoneRadius && torchRadius <= 8.5f);
		assertEquals(0.0f, HeldWorldLightMath.effectiveRadius(0.0f, 8.5f));

		float maxLight = HeldWorldLightMath.blockLight240(14.0f, 0.85f);
		assertTrue(maxLight > 180.0f && maxLight <= 240.0f);
		assertEquals(maxLight, HeldWorldLightMath.evaluateLight240(0.0f, torchRadius, maxLight), 0.01f);
		float mid = HeldWorldLightMath.evaluateLight240(torchRadius * 0.5f, torchRadius, maxLight);
		assertEquals(maxLight * 0.25f, mid, 0.05f);
		assertEquals(0.0f, HeldWorldLightMath.evaluateLight240(torchRadius, torchRadius, maxLight));
		assertEquals(0.0f, HeldWorldLightMath.evaluateLight240(torchRadius + 2.0f, torchRadius, maxLight));
	}
}
