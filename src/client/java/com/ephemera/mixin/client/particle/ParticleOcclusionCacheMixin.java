package com.ephemera.mixin.client.particle;

import com.ephemera.render.culling.ParticleOcclusionCacheAccess;
import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(Particle.class)
abstract class ParticleOcclusionCacheMixin implements ParticleOcclusionCacheAccess {
	@Unique private long ephemera$occKey;
	@Unique private long ephemera$occState;

	@Override
	public long ephemera$occKey() {
		return this.ephemera$occKey;
	}

	@Override
	public long ephemera$occState() {
		return this.ephemera$occState;
	}

	@Override
	public void ephemera$setOccCache(long key, long state) {
		this.ephemera$occKey = key;
		this.ephemera$occState = state;
	}
}
