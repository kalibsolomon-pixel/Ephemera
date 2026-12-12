package com.ephemera.mixin.common.worldgen;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ephemera.engine.worldgen.SamplerContextBufferReleaser;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.junit.jupiter.api.Test;

/**
 * Covers Wave 22's {@link SamplerContextCloseMixin} release path through
 * {@link SamplerContextBufferReleaser#releaseCells}: cached {@link ScopedDensityBuffer} instances are
 * returned to their {@link DensityBufferPool} so subsequent chunks reuse them instead of leaking
 * pooled {@code float[]} buffers on every chunk close, cells are cleared, and a second release is a
 * no-op. Stub cells stand in for {@code SamplerContext.CacheCell}, which only implements
 * {@link SamplerContextCacheCellAccessor} once Mixin weaves it at runtime.
 */
final class Wave22SamplerContextRelease263Test {
	private static final class StubCell implements SamplerContextCacheCellAccessor {
		ScopedDensityBuffer buffer;
		DensityVolume volume = new DensityVolume(16, 16, 16, 0, 0, 0);

		StubCell(ScopedDensityBuffer buffer) {
			this.buffer = buffer;
		}

		@Override
		public ScopedDensityBuffer ephemera$getBuffer() {
			return this.buffer;
		}

		@Override
		public void ephemera$setBuffer(ScopedDensityBuffer buffer) {
			this.buffer = buffer;
		}

		@Override
		public void ephemera$setVolume(DensityVolume volume) {
			this.volume = volume;
		}
	}

	@Test
	void releasesCachedBuffersBackToPoolAndIgnoresDoubleRelease() {
		DensityBufferPool pool = new DensityBufferPool(200);
		ScopedDensityBuffer b0 = pool.acquire(1024);
		ScopedDensityBuffer b1 = pool.acquire(2048);
		assertTrue(pool.isEmpty());

		StubCell c0 = new StubCell(b0);
		StubCell c1 = new StubCell(b1);
		Object[] cells = {c0, null, new Object(), c1};

		SamplerContextBufferReleaser.releaseCells(cells);
		assertNull(c0.buffer);
		assertNull(c0.volume);
		assertNull(c1.buffer);
		assertNull(c1.volume);

		// A second release (e.g. NoiseChunk closed twice) must not hand the same buffer out twice.
		SamplerContextBufferReleaser.releaseCells(cells);
		SamplerContextBufferReleaser.releaseCells(null);

		assertSame(b0, pool.acquire(1024));
		assertSame(b1, pool.acquire(2048));
		assertTrue(pool.isEmpty());
	}
}
