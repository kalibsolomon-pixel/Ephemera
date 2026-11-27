package com.ephemera.core.culling;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class ShadowPieceHashTest {
	@Test
	void symmetricHalfBlockOffsetsDoNotSelfCollide() {
		int iy = Float.floatToRawIntBits(0.0f);
		int alpha = 128;
		int mask = 2047; // 2048 sets (2-way => 4096 entries)
		int h00 = ShadowPieceHash.mix(Float.floatToRawIntBits(-0.5f), iy, Float.floatToRawIntBits(-0.5f), alpha) & mask;
		int h01 = ShadowPieceHash.mix(Float.floatToRawIntBits(-0.5f), iy, Float.floatToRawIntBits(0.5f), alpha) & mask;
		int h10 = ShadowPieceHash.mix(Float.floatToRawIntBits(0.5f), iy, Float.floatToRawIntBits(-0.5f), alpha) & mask;
		int h11 = ShadowPieceHash.mix(Float.floatToRawIntBits(0.5f), iy, Float.floatToRawIntBits(0.5f), alpha) & mask;
		assertNotEquals(h00, h01);
		assertNotEquals(h00, h10);
		assertNotEquals(h00, h11);
		assertNotEquals(h01, h10);
		assertNotEquals(h01, h11);
		assertNotEquals(h10, h11);
	}

	@Test
	void denseCrowdTwoWayFitsWithoutBucketOverflow() {
		int sets = 2048;
		int mask = sets - 1;
		Map<Integer, Set<String>> bucketDistinctKeys = new HashMap<>();
		int iy = Float.floatToRawIntBits(0.0f);
		// Exact dense_world_crowd pig layout: 40 visible pigs x 4 surrounding blocks (distinct keys)
		for (int i = 0; i < 40; i++) {
			double ex = -7.5 + (i % 16) * 1.0;
			double ez = 4.5 + (i / 16) * 0.9;
			int bx0 = (int) Math.floor(ex - 0.5);
			int bz0 = (int) Math.floor(ez - 0.5);
			int alpha = 110 + (i % 7);
			for (int dx = 0; dx <= 1; dx++) {
				for (int dz = 0; dz <= 1; dz++) {
					float rx = (float) ((bx0 + dx) - ex);
					float rz = (float) ((bz0 + dz) - ez);
					int ix = Float.floatToRawIntBits(rx);
					int iz = Float.floatToRawIntBits(rz);
					int bucket = ShadowPieceHash.mix(ix, iy, iz, alpha) & mask;
					bucketDistinctKeys.computeIfAbsent(bucket, k -> new HashSet<>()).add(ix + ":" + iz + ":" + alpha);
				}
			}
		}
		long overflowing = bucketDistinctKeys.values().stream().filter(s -> s.size() > 2).count();
		assertEquals(0L, overflowing, "2-way 2048-set cache must have zero bucket overflows on dense_world_crowd");
	}
}
