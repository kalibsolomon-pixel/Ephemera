package com.ephemera.render.culling;

/**
 * Per-particle 2-long cache of the last resolved {@link com.ephemera.core.culling.ParticleCellOcclusion}
 * proof (cell key + packed {@code (epoch << 1) | hidden}) so particles remaining in the same block
 * cell within the same camera/terrain epoch skip table hashing and cache-line probes.
 */
public interface ParticleOcclusionCacheAccess {
	long ephemera$occKey();

	long ephemera$occState();

	void ephemera$setOccCache(long key, long state);
}
