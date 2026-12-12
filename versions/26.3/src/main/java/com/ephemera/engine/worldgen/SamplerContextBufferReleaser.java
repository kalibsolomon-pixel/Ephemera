package com.ephemera.engine.worldgen;

/**
 * Releases {@code ScopedDensityBuffer} instances retained in {@code SamplerContext.cacheCells} back
 * to their {@code DensityBufferArena} when the owning {@code NoiseChunk} closes.
 */
public interface SamplerContextBufferReleaser {
	void ephemera$releaseCachedBuffers();
}
