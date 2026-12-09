package com.ephemera.mixin.client.particle;

import com.ephemera.render.culling.ParticleOcclusionCacheAccess;
import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(Particle.class)
abstract class ParticleOcclusionCacheMixin implements ParticleOcclusionCacheAccess {
	@Unique private long ephemera$occKey;
	@Unique private long ephemera$occState;
	@Unique private long ephemera$lightState;
	@Unique private int ephemera$lightX;
	@Unique private int ephemera$lightY;
	@Unique private int ephemera$lightZ;
	@Unique private int ephemera$lightValue;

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

	@Override
	public long ephemera$lightState() {
		return this.ephemera$lightState;
	}

	@Override
	public int ephemera$lightX() {
		return this.ephemera$lightX;
	}

	@Override
	public int ephemera$lightY() {
		return this.ephemera$lightY;
	}

	@Override
	public int ephemera$lightZ() {
		return this.ephemera$lightZ;
	}

	@Override
	public int ephemera$lightValue() {
		return this.ephemera$lightValue;
	}

	@Override
	public void ephemera$setLightCache(long state, int x, int y, int z, int value) {
		this.ephemera$lightState = state;
		this.ephemera$lightX = x;
		this.ephemera$lightY = y;
		this.ephemera$lightZ = z;
		this.ephemera$lightValue = value;
	}
}
