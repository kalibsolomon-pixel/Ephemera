package com.ephemera.render.culling;

/**
 * Per-particle cache of the last resolved {@link com.ephemera.core.culling.ParticleCellOcclusion}
 * proof (cell key + packed {@code (epoch << 1) | hidden}) and base {@code Particle.getLightCoords}
 * result (packed {@code (lightEpoch << 1) | loaded} + uninterpolated coordinates + light value) so
 * particles skip table hashing and cache-line probes across inter-tick frames.
 */
public interface ParticleOcclusionCacheAccess {
	long ephemera$occKey();

	long ephemera$occState();

	void ephemera$setOccCache(long key, long state);

	long ephemera$lightState();

	double ephemera$lightX();

	double ephemera$lightY();

	double ephemera$lightZ();

	int ephemera$lightValue();

	void ephemera$setLightCache(long state, double x, double y, double z, int value);
}
