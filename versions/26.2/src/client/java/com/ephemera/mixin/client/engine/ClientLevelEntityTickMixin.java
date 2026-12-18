package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Only registered on 26.2. In 26.3 the vanilla path calls Entity.commonTick(),
 * which advances network interpolation and the invulnerability timer.
 */
@Mixin(ClientLevel.class)
abstract class ClientLevelEntityTickMixin {
	@Shadow protected abstract void tickPassenger(Entity vehicle, Entity passenger);

	@Inject(method = "tickNonPassenger", at = @At("HEAD"), cancellable = true)
	private void ephemera$fastTickNonPassenger(Entity entity, CallbackInfo ci) {
		if (!EphemeraCommon.config().engineFastEntityLookup || Profiler.get() != InactiveProfiler.INSTANCE) {
			return;
		}
		// Avoid allocating entity.typeHolder()::getRegisteredName Supplier + Iterator on empty passengers.
		entity.setOldPosAndRot();
		entity.tickCount++;
		entity.tick();
		var passengers = entity.getPassengers();
		for (int i = 0, n = passengers.size(); i < n; i++) {
			this.tickPassenger(entity, passengers.get(i));
		}
		ci.cancel();
	}
}
