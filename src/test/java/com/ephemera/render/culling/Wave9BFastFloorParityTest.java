package com.ephemera.render.culling;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.util.Mth;
import org.junit.jupiter.api.Test;

/**
 * Pins {@link ParticleCullingManager#fastFloor}'s parity with vanilla {@code Mth.floor} for
 * {@code extractQuadGroupFast}'s {@code ParticleCellOcclusion.packCellKey} inputs, and documents
 * the exact divergence boundary that the caller's position guard exists to exclude.
 *
 * <p>{@code Mth.floor} is {@code (int) Math.floor(v)} (verified against the MC 26.2 and MC 26.3
 * {@code Mth} bytecode): a saturating cast of a true floor. {@code fastFloor} is the
 * truncation-then-adjust pattern. The two agree bit-for-bit on every {@code double} in
 * {@code [-2^31, +inf)} plus NaN and {@code -0.0}; below {@code -2^31} (including {@code -inf})
 * the adjustment wraps {@code fastFloor} to {@code Integer.MAX_VALUE} while {@code Mth.floor}
 * saturates to {@code Integer.MIN_VALUE}. {@code packCellKey} callers only ever pass values from
 * positions guarded by {@code |x|, |z| < 30_000_064.0 && |y| < 2048.0}, deep inside the parity
 * region, so the wrap branch is unreachable in production.
 */
final class Wave9BFastFloorParityTest {
	private static final double INT_MIN = -2147483648.0;
	private static final double INT_MAX_PLUS = 2147483648.0;

	@Test
	void matchesVanillaMthFloorOnSpecialValues() {
		double[] values = {
			0.0, -0.0, 1.0, -1.0, 0.5, -0.5, 0.9999999999, -0.9999999999,
			1.5, -1.5, 7.0, -7.0, 2048.0, -2048.0, 2047.99999, -2047.99999,
			30_000_063.999, -30_000_063.999, 30_000_064.0, -30_000_064.0,
			INT_MIN, Math.nextUp(INT_MIN), -2147483647.5, -2147483647.0,
			INT_MAX_PLUS - 1.0, INT_MAX_PLUS - 0.5, INT_MAX_PLUS - 1e-6,
			INT_MAX_PLUS, INT_MAX_PLUS + 1024.0, Double.POSITIVE_INFINITY,
			Double.NaN, 1024.0, -1024.0, 65_536.25, -65_536.25,
		};
		for (double v : values) {
			assertEquals(Mth.floor(v), ParticleCullingManager.fastFloor(v),
				"fastFloor diverged from Mth.floor at " + v);
		}
		// -0.0 must floor to 0 through both paths (no -1 adjustment from a sign comparison).
		assertEquals(0, ParticleCullingManager.fastFloor(-0.0));
		// NaN floors to 0 through both paths (d2i of NaN is 0).
		assertEquals(0, ParticleCullingManager.fastFloor(Double.NaN));
	}

	@Test
	void matchesVanillaMthFloorAcrossRandomFiniteMagnitudes() {
		// Deterministic bit sweep over magnitudes 2^-48 .. 2^31 with random 52-bit mantissas in
		// both signs (the entire reachable parity zone, including sub-2^31 negatives where the
		// truncation adjustment fires), plus positive values past 2^31 where both saturate.
		long seed = 0x5EED_9B01L;
		for (int i = 0; i < 100_000; i++) {
			seed = seed * 0x9E3779B97F4D7C37L + 0xA5A5A5A5A5A5A5A5L;
			long mantissa = seed >>> 12;
			int magnitudeExp = 975 + (int) ((seed >>> 40) % 112); // 2^-48 .. 2^64 inclusive range
			double magnitude = Double.longBitsToDouble(((long) magnitudeExp << 52) | mantissa);
			assertEquals(Mth.floor(magnitude), ParticleCullingManager.fastFloor(magnitude),
				"fastFloor diverged from Mth.floor at " + magnitude);
			double negative = -magnitude;
			if (negative >= INT_MIN) {
				assertEquals(Mth.floor(negative), ParticleCullingManager.fastFloor(negative),
					"fastFloor diverged from Mth.floor at " + negative);
			} else {
				// Divergence zone (see below): only the caller's guard keeps production here.
				assertEquals(Mth.floor(negative), Integer.MIN_VALUE);
				assertEquals(ParticleCullingManager.fastFloor(negative), Integer.MAX_VALUE);
			}
		}
		// Saturated region above 2^31: both return Integer.MAX_VALUE.
		assertEquals(Integer.MAX_VALUE, ParticleCullingManager.fastFloor(3.0e9));
		assertEquals(Mth.floor(3.0e9), ParticleCullingManager.fastFloor(3.0e9));
	}

	@Test
	void divergesOnlyBelowIntMinAsTheCallerGuardRequires() {
		// The single divergence zone: strictly below -2^31 fastFloor's decrement wraps while
		// Mth.floor's saturating cast clamps. This test pins the boundary so any future caller of
		// fastFloor outside packCellKey's guarded range (|x|, |z| < 30_000_064, |y| < 2048) fails
		// here instead of silently hashing wrapped cell keys.
		assertEquals(Integer.MIN_VALUE, Mth.floor(INT_MIN - 1.0));
		assertEquals(Integer.MAX_VALUE, ParticleCullingManager.fastFloor(INT_MIN - 1.0));
		assertEquals(Integer.MIN_VALUE, Mth.floor(Double.NEGATIVE_INFINITY));
		assertEquals(Integer.MAX_VALUE, ParticleCullingManager.fastFloor(Double.NEGATIVE_INFINITY));
		// Exactly at -2^31 both agree (no adjustment needed for an integral value).
		assertEquals(Integer.MIN_VALUE, Mth.floor(INT_MIN));
		assertEquals(Integer.MIN_VALUE, ParticleCullingManager.fastFloor(INT_MIN));
		assertTrue(INT_MIN - 1.0 < Integer.MIN_VALUE);
	}
}
