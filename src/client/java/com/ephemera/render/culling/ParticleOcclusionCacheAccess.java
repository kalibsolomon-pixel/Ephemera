package com.ephemera.render.culling;

/**
 * Per-particle cache of the last resolved {@link com.ephemera.core.culling.ParticleCellOcclusion}
 * proof (cell key + packed {@code (epoch << 1) | hidden}) and base {@code Particle.getLightCoords}
 * result (packed {@code (lightEpoch << 1) | loaded} + exact block cell + light value) so
 * particles skip table hashing and cache-line probes across inter-tick frames.
 */
public interface ParticleOcclusionCacheAccess {
	long ephemera$occKey();

	long ephemera$occState();

	void ephemera$setOccCache(long key, long state);

	/** Single-call occlusion cache lookup; returns {@code 1} occluded, {@code 0} visible, or {@code -1} on miss. */
	default int ephemera$cachedOcc(long epoch, long cellKey) {
		long st = ephemera$occState();
		if ((st >>> 1) == epoch && ephemera$occKey() == cellKey) {
			return (int) (st & 1L);
		}
		return -1;
	}

	long ephemera$lightState();

	int ephemera$lightX();

	int ephemera$lightY();

	int ephemera$lightZ();

	int ephemera$lightValue();

	void ephemera$setLightCache(long state, int x, int y, int z, int value);

	/** Single-call light cache lookup; returns the cached packed light or {@code -1} on miss. */
	default int ephemera$cachedLight(long epoch, int bx, int by, int bz) {
		long st = ephemera$lightState();
		if (st != 0L
				&& (st >>> 1) == epoch
				&& ephemera$lightX() == bx
				&& ephemera$lightY() == by
				&& ephemera$lightZ() == bz) {
			return ephemera$lightValue();
		}
		return -1;
	}

	/** Per-particle cached {@code ParticleCullingManager} quad flags ({@code < 0} when resolved). */
	default short ephemera$quadFlags() {
		return 0;
	}

	default void ephemera$setQuadFlags(short flags) {
	}

	/** Per-particle cached constant {@code SingleQuadParticle.Layer}, or {@code null} if dynamic/unset. */
	default Object ephemera$constLayer() {
		return null;
	}

	default void ephemera$setConstLayer(Object layer) {
	}
}
