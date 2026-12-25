package com.ephemera.mixin.common;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Caches immutable {@code Fluid.isEmpty()} on {@link FluidState} at construction time (falling back
 * lazily via {@code original.call} if companion {@link FluidAccess} is absent) and lazily caches
 * {@code isRandomlyTicking()} via a tri-state byte for full modded-fluid safety.
 */
@Mixin(FluidState.class)
abstract class FluidStateFastMixin {
	@Shadow public abstract Fluid getType();

	@Unique private boolean ephemera$empty;
	@Unique private boolean ephemera$emptyCached;
	@Unique private byte ephemera$randomTickState; // 0 = unknown, 1 = true, -1 = false

	@Inject(method = "<init>", at = @At("TAIL"))
	private void ephemera$cacheEmpty(CallbackInfo ci) {
		Fluid type = getType();
		if (type instanceof FluidAccess access) {
			this.ephemera$empty = access.ephemera$isEmpty();
			this.ephemera$emptyCached = true;
		}
	}

	@WrapOperation(
		method = "isEmpty",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/material/Fluid;isEmpty()Z")
	)
	private boolean ephemera$fastIsEmpty(Fluid fluid, Operation<Boolean> original) {
		if (this.ephemera$emptyCached) {
			return this.ephemera$empty;
		}
		boolean empty = original.call(fluid);
		this.ephemera$empty = empty;
		this.ephemera$emptyCached = true;
		return empty;
	}

	@WrapOperation(
		method = "isRandomlyTicking",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/material/Fluid;isRandomlyTicking()Z")
	)
	private boolean ephemera$fastIsRandomlyTicking(Fluid fluid, Operation<Boolean> original) {
		byte s = this.ephemera$randomTickState;
		if (s != 0) {
			return s > 0;
		}
		boolean ticking = original.call(fluid);
		this.ephemera$randomTickState = (byte) (ticking ? 1 : -1);
		return ticking;
	}
}
