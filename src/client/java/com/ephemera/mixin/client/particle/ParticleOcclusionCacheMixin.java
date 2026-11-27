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
	@Unique private double ephemera$lightX;
	@Unique private double ephemera$lightY;
	@Unique private double ephemera$lightZ;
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
	public double ephemera$lightX() {
		return this.ephemera$lightX;
	}

	@Override
	public double ephemera$lightY() {
		return this.ephemera$lightY;
	}

	@Override
	public double ephemera$lightZ() {
		return this.ephemera$lightZ;
	}

	@Override
	public int ephemera$lightValue() {
		return this.ephemera$lightValue;
	}

	@Override
	public void ephemera$setLightCache(long state, double x, double y, double z, int value) {
		this.ephemera$lightState = state;
		this.ephemera$lightX = x;
		this.ephemera$lightY = y;
		this.ephemera$lightZ = z;
		this.ephemera$lightValue = value;
	}
}
