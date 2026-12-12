package com.ephemera.engine.worldgen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.junit.jupiter.api.Test;

/**
 * Covers Wave 22's {@link BiomeGenBufferScope}: buffers acquired inside a biome-generation scope
 * come from the active {@link DensityBufferPool} and are returned on exit so subsequent chunks
 * reuse the exact same instances; callers outside a scope get unpooled buffers; nested scopes
 * unwind independently.
 */
final class Wave22BiomeGenBufferScope263Test {
	@Test
	void poolsClimateBuffersInsideScopeAndReusesAcrossChunks() {
		// Outside scope: unpooled DensityBuffer, not ScopedDensityBuffer.
		DensityBuffer unpooled = BiomeGenBufferScope.acquireOrUnpooled(512);
		assertFalse(unpooled instanceof ScopedDensityBuffer);
		assertEquals(512, unpooled.size());

		DensityBufferPool pool = new DensityBufferPool(200);
		BiomeGenBufferScope.enter(pool);
		DensityBuffer[] firstPass = new DensityBuffer[6];
		for (int i = 0; i < 6; i++) {
			firstPass[i] = BiomeGenBufferScope.acquireOrUnpooled(1536);
			assertTrue(firstPass[i] instanceof ScopedDensityBuffer);
		}
		assertTrue(pool.isEmpty());
		BiomeGenBufferScope.exitAndRelease(pool);
		assertFalse(pool.isEmpty());

		// Second chunk using the same pool must reuse all 6 buffers with zero new allocations.
		BiomeGenBufferScope.enter(pool);
		for (int i = 0; i < 6; i++) {
			DensityBuffer reused = BiomeGenBufferScope.acquireOrUnpooled(1536);
			boolean matched = false;
			for (DensityBuffer prev : firstPass) {
				if (prev == reused) {
					matched = true;
					break;
				}
			}
			assertTrue(matched, "Expected buffer " + i + " to be reused from pool");
		}
		assertTrue(pool.isEmpty());
		BiomeGenBufferScope.exitAndRelease(pool);
		assertFalse(pool.isEmpty());

		// After exit, outer callers again receive unpooled buffers.
		DensityBuffer after = BiomeGenBufferScope.acquireOrUnpooled(256);
		assertFalse(after instanceof ScopedDensityBuffer);
	}

	@Test
	void nestedScopesUnwindIndependently() {
		DensityBufferPool outer = new DensityBufferPool(200);
		DensityBufferPool inner = new DensityBufferPool(200);

		BiomeGenBufferScope.enter(outer);
		DensityBuffer outerBuf = BiomeGenBufferScope.acquireOrUnpooled(1024);
		BiomeGenBufferScope.enter(inner);
		DensityBuffer innerBuf = BiomeGenBufferScope.acquireOrUnpooled(2048);
		BiomeGenBufferScope.exitAndRelease(inner);
		assertSame(innerBuf, inner.acquire(2048));

		assertTrue(outer.isEmpty());
		BiomeGenBufferScope.exitAndRelease(outer);
		assertSame(outerBuf, outer.acquire(1024));
	}
}
