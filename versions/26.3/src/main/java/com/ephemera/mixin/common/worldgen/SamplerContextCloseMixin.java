package com.ephemera.mixin.common.worldgen;

import com.ephemera.engine.worldgen.SamplerContextBufferReleaser;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Allows {@link NoiseChunkCloseMixin} to return every cached {@link ScopedDensityBuffer} held in
 * {@code SamplerContext.cacheCells} back to the owning {@code DensityBufferPool} when a
 * {@code NoiseChunk} closes. Vanilla MC 26.3 releases the pool without closing cached cell
 * buffers, leaking ~50 MB/s of pooled {@code float[]} buffers during chunk generation and bursts.
 */
@Mixin(SamplerContext.class)
abstract class SamplerContextCloseMixin implements SamplerContextBufferReleaser {
	@Shadow
	private SamplerContext.CacheCell[] cacheCells;

	@Override
	public void ephemera$releaseCachedBuffers() {
		SamplerContext.CacheCell[] cells = this.cacheCells;
		if (cells == null) {
			return;
		}
		for (int i = 0; i < cells.length; i++) {
			SamplerContext.CacheCell cell = cells[i];
			if (cell == null) {
				continue;
			}
			if (cell instanceof SamplerContextCacheCellAccessor acc) {
				ScopedDensityBuffer buf = acc.ephemera$getBuffer();
				if (buf != null) {
					acc.ephemera$setBuffer(null);
					acc.ephemera$setVolume(null);
					buf.close();
				}
			}
		}
	}
}
