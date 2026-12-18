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
	@Unique private short ephemera$quadFlags;
	@Unique private Object ephemera$constLayer;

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
	public int ephemera$cachedOcc(long epoch, long cellKey) {
		long st = this.ephemera$occState;
		if ((st >>> 1) == epoch && this.ephemera$occKey == cellKey) {
			return (int) (st & 1L);
		}
		return -1;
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

	@Override
	public int ephemera$cachedLight(long epoch, int bx, int by, int bz) {
		long st = this.ephemera$lightState;
		if (st != 0L
				&& (st >>> 1) == epoch
				&& this.ephemera$lightX == bx
				&& this.ephemera$lightY == by
				&& this.ephemera$lightZ == bz) {
			return this.ephemera$lightValue;
		}
		return -1;
	}

	@Override
	public short ephemera$quadFlags() {
		return this.ephemera$quadFlags;
	}

	@Override
	public void ephemera$setQuadFlags(short flags) {
		this.ephemera$quadFlags = flags;
	}

	@Override
	public Object ephemera$constLayer() {
		return this.ephemera$constLayer;
	}

	@Override
	public void ephemera$setConstLayer(Object layer) {
		this.ephemera$constLayer = layer;
	}
}
