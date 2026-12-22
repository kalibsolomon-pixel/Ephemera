package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.EntityOcclusionManager;
import com.ephemera.render.culling.EntityVisibilityCache;
import com.ephemera.render.culling.EntitySweepMemo;
import com.ephemera.render.culling.RendererTypeCache;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Entity.class)
abstract class EntityRenderCacheMixin implements RendererTypeCache, EntityVisibilityCache {
	@Unique private Object ephemera$dispatcher, ephemera$cachedRenderer;
	@Unique private long ephemera$renderGeneration;
	@Unique private long ephemera$excludeEpoch = Long.MIN_VALUE;
	@Unique private int ephemera$excludeFlags;
	@Unique private EntitySweepMemo ephemera$sweep;

	@Override public EntitySweepMemo ephemera$sweepMemo() {
		if (ephemera$sweep == null) ephemera$sweep = new EntitySweepMemo();
		return ephemera$sweep;
	}

	@Override public Object ephemera$renderer(Object dispatcher, long generation) {
		return dispatcher == ephemera$dispatcher && generation == ephemera$renderGeneration ? ephemera$cachedRenderer : null;
	}
	@Override public void ephemera$renderer(Object dispatcher, long generation, Object renderer) {
		ephemera$dispatcher = dispatcher;
		ephemera$renderGeneration = generation;
		ephemera$cachedRenderer = renderer;
	}
	@Override public void ephemera$clearRenderer() {
		ephemera$dispatcher = ephemera$cachedRenderer = null;
	}
	@Override public boolean ephemera$excluded(long epoch) {
		if (ephemera$excludeEpoch != epoch) {
			ephemera$excludeFlags = EntityOcclusionManager.stableExclusionFlags((Entity) (Object) this);
			ephemera$excludeEpoch = epoch;
		}
		return ephemera$excludeFlags != 0;
	}

	@Inject(method = {"removeVehicle", "addPassenger", "removePassenger",
		"onSyncedDataUpdated(Lnet/minecraft/network/syncher/EntityDataAccessor;)V"}, at = @At("RETURN"))
	private void ephemera$invalidateMount(CallbackInfo ci) { ephemera$excludeEpoch = Long.MIN_VALUE; }

	@Inject(method = "startRiding(Lnet/minecraft/world/entity/Entity;ZZ)Z", at = @At("RETURN"))
	private void ephemera$invalidateRider(CallbackInfoReturnable<Boolean> ci) { ephemera$excludeEpoch = Long.MIN_VALUE; }
}
