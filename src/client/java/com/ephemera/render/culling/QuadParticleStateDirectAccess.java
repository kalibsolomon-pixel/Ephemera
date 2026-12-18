package com.ephemera.render.culling;

import net.minecraft.client.particle.SingleQuadParticle;
import org.jspecify.annotations.Nullable;

/**
 * Direct layer-storage lookup and batched particle-count update on {@code QuadParticleRenderState}
 * so {@link ParticleCullingManager} can write inline particles directly into flat storage arrays
 * without 16-argument stack-spilled {@code state.add(...)} calls.
 */
public interface QuadParticleStateDirectAccess {
	@Nullable Object ephemera$storageForLayer(SingleQuadParticle.Layer layer);

	void ephemera$addParticleCount(int delta);
}
