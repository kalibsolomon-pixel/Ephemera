package com.ephemera.core.terrain;

import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TerrainPlanBoundsTest {
	private static final float OFF = Float.MAX_VALUE;
	private final TerrainPlanBounds bounds = new TerrainPlanBounds();

	@Test
	void nearestOmissionLimitsTravelFromTheOriginalCamera() {
		bounds.begin(0, 0, 0, true, OFF, 60);
		assertTrue(bounds.cull(64, 0, 0));
		assertTrue(bounds.cull(128, 0, 0));
		assertTrue(bounds.cull(0, -80, 0));
		assertEquals(3, bounds.culled());
		bounds.finish(false);
		assertTrue(bounds.allows(2.9, 2.9, 0));
		assertFalse(bounds.allows(3.1, 0, 0));
		assertFalse(bounds.allows(0, -3.1, 0));
		assertFalse(bounds.allows(2.8, 0, 2.8));
	}

	@Test
	void cpuDirectionStillRestrictsMovementAndResetForgetsPreviousPlan() {
		bounds.begin(3, 4, 5, false, 8, 8);
		assertFalse(bounds.fogEnabled());
		bounds.finish(true);
		assertTrue(bounds.allows(3.25, 3.75, 5.25));
		assertFalse(bounds.allows(3, 4, 5.251));
		bounds.begin(3, 4, 5, true, OFF, 64);
		assertFalse(bounds.cull(0, 0, 0));
		bounds.finish(false);
		assertTrue(bounds.allows(300, 400, 500));
	}

	@Test
	void everyRejectedBoxRemainsFoggedThroughoutAllowedMoves() {
		Random rng = new Random(142);
		for (int i = 0; i < 20000; i++) {
			double x = rng.nextDouble(-128, 128), y = rng.nextDouble(-128, 128), z = rng.nextDouble(-128, 128);
			float env = i % 3 == 0 ? OFF : 110, rd = i % 3 == 1 ? OFF : 90;
			bounds.begin(x, y, z, true, env, rd);
			boolean rejected = bounds.cull(-16, 16, 0);
			assertEquals(fogged(x, y, z, env, rd, 1.25), rejected);
			bounds.finish(false);
			if (!rejected) continue;
			assertTrue(bounds.allows(x + 0.25, y - 0.25, z + 0.25));
			for (int j = 0; j < 10; j++) {
				double a = x + rng.nextDouble(-32, 32), b = y + rng.nextDouble(-32, 32), c = z + rng.nextDouble(-32, 32);
				if (bounds.allows(a, b, c)) assertTrue(fogged(a, b, c, env, rd, 1.0));
			}
		}
	}

	private static boolean fogged(double x, double y, double z, float env, float rd, double p) {
		return FastFrustumMath.isFullyFogged(-16 - x - p, 16 - y - p, -z - p, -x + p, 32 - y + p, 16 - z + p, env, rd);
	}
}
