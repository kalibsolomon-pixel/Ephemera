package com.ephemera.engine.common;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WaveNCollidedAlongVectorTest {

	@Test
	void emptyBoxesAlwaysReturnsFalse() {
		assertFalse(FastCubeCollision.collidedAlongVector(0, 0, 0, 1, 2, 1, 1, 0, 0, List.of()));
	}

	@Test
	void edgeAndEpsilonCasesMatchVanillaExactly() {
		List<AABB> cases = List.of(
			new AABB(0, 0, 0, 1, 1, 1),
			new AABB(1, 0, 0, 2, 0.5, 1),
			new AABB(-0.25, 0.1, 0.3, 0.75, 1.9, 1.2),
			new AABB(10000.0, 64.0, -25000.0, 10001.0, 65.0, -24999.0)
		);
		double[][] deltas = {
			{0, 0, 0},
			{1e-8, 0, 0}, {-1e-8, 0, 0},
			{1e-7, 0, 0}, {-1e-7, 0, 0},
			{2e-7, 0, 0}, {-2e-7, 0, 0},
			{0, 1e-7, 0}, {0, -1e-7, 0},
			{0, 0, 1e-7}, {0, 0, -1e-7},
			{0.5, -0.3, 0.2}, {-1.2, 0.8, -0.9},
			{5.0, 0.0, 0.0}, {0.0, -4.0, 0.0}, {0.0, 0.0, 3.0}
		};
		for (AABB entity : cases) {
			for (double[] d : deltas) {
				Vec3 delta = new Vec3(d[0], d[1], d[2]);
				List<AABB> targets = List.of(
					entity.move(d[0] * 0.5, d[1] * 0.5, d[2] * 0.5),
					entity.move(1.0, 0.0, 0.0),
					entity.move(0.0, -1.0, 0.0),
					entity.move(1.0 - 1e-7, 0.0, 0.0),
					entity.move(1.0 + 1e-7, 0.0, 0.0)
				);
				for (AABB target : targets) {
					List<AABB> one = List.of(target);
					boolean expected = entity.collidedAlongVector(delta, one);
					boolean actual = FastCubeCollision.collidedAlongVector(
						entity.minX, entity.minY, entity.minZ,
						entity.maxX, entity.maxY, entity.maxZ,
						d[0], d[1], d[2], one);
					assertEquals(expected, actual, () -> "Mismatch for entity=" + entity + " delta=" + delta + " target=" + target);
				}
			}
		}
		// Direct sweep through an obstacle must hit.
		AABB box = new AABB(0.0, 0.0, 0.0, 0.6, 1.8, 0.6);
		assertTrue(FastCubeCollision.collidedAlongVector(
			box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ,
			4.0, 0.0, 0.0, List.of(new AABB(2.0, 0.0, 0.0, 3.0, 1.0, 1.0))));
	}

	@Test
	void randomizedSweepsMatchVanillaBitForBit() {
		Random rng = new Random(0x5EED_4A7E_1234L);
		int hits = 0;
		int misses = 0;
		for (int i = 0; i < 5000; i++) {
			double cx = (rng.nextDouble() - 0.5) * 2000.0;
			double cy = (rng.nextDouble() - 0.5) * 256.0;
			double cz = (rng.nextDouble() - 0.5) * 2000.0;
			double halfW = 0.1 + rng.nextDouble() * 1.2;
			double height = 0.2 + rng.nextDouble() * 2.5;
			AABB entity = new AABB(cx - halfW, cy, cz - halfW, cx + halfW, cy + height, cz + halfW);

			double dx = (rng.nextDouble() - 0.5) * 4.0;
			double dy = (rng.nextDouble() - 0.5) * 4.0;
			double dz = (rng.nextDouble() - 0.5) * 4.0;
			if (rng.nextInt(8) == 0) {
				dx = (rng.nextDouble() - 0.5) * 4e-7;
			}
			Vec3 delta = new Vec3(dx, dy, dz);

			int boxCount = 1 + rng.nextInt(4);
			List<AABB> boxes = new ArrayList<>(boxCount);
			for (int j = 0; j < boxCount; j++) {
				double bx = cx + (rng.nextDouble() - 0.5) * 5.0;
				double by = cy + (rng.nextDouble() - 0.5) * 5.0;
				double bz = cz + (rng.nextDouble() - 0.5) * 5.0;
				boxes.add(new AABB(bx, by, bz, bx + 0.2 + rng.nextDouble() * 1.5,
					by + 0.2 + rng.nextDouble() * 1.5, bz + 0.2 + rng.nextDouble() * 1.5));
			}

			boolean expected = entity.collidedAlongVector(delta, boxes);
			boolean actual = FastCubeCollision.collidedAlongVector(
				entity.minX, entity.minY, entity.minZ,
				entity.maxX, entity.maxY, entity.maxZ,
				dx, dy, dz, boxes);
			int iter = i;
			assertEquals(expected, actual, () -> "Mismatch at iter " + iter);
			if (actual) {
				hits++;
			} else {
				misses++;
			}
		}
		assertTrue(hits > 500 && misses > 500, "Test should cover both hits (" + hits + ") and misses (" + misses + ")");
	}
}
