package com.ephemera.mixin.common.worldgen;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$ShiftedNoise")
public abstract class DensityShiftedNoiseIdentityMixin {
	@Shadow @Final private DensityFunction shiftX;
	@Shadow @Final private DensityFunction shiftY;
	@Shadow @Final private DensityFunction shiftZ;
	@Shadow @Final private DensityFunction.NoiseHolder noise;

	// Vanilla maps each child before the constructor call. Keep that visit order and
	// use vanilla's constructor when any input changes.
	@Coerce
	@WrapOperation(
		method = "mapChildren(Lnet/minecraft/world/level/levelgen/DensityFunction$Visitor;)Lnet/minecraft/world/level/levelgen/DensityFunction;",
		at = @At(value = "NEW", target = "net/minecraft/world/level/levelgen/DensityFunctions$ShiftedNoise")
	)
	private Object ephemera$reuseUnchanged(
		DensityFunction mappedX, DensityFunction mappedY, DensityFunction mappedZ,
		double xzScale, double yScale, DensityFunction.NoiseHolder mappedNoise, Operation<Object> original
	) {
		if (mappedX == this.shiftX && mappedY == this.shiftY && mappedZ == this.shiftZ && mappedNoise == this.noise) {
			return this;
		}
		return original.call(mappedX, mappedY, mappedZ, xzScale, yScale, mappedNoise);
	}
}
