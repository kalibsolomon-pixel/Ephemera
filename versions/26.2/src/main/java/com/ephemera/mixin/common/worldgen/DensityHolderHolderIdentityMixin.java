package com.ephemera.mixin.common.worldgen;

import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(DensityFunctions.HolderHolder.class)
public abstract class DensityHolderHolderIdentityMixin {
	@Shadow @Final private Holder<DensityFunction> function;

	/**
	 * @author Ephemera
	 * @reason Reuse the holder and wrapper when their value maps to itself.
	 */
	@Overwrite
	public DensityFunction mapChildren(DensityFunction.Visitor visitor) {
		DensityFunction value = this.function.value();
		DensityFunction mapped = visitor.apply(value);
		if (mapped == value) {
			return (DensityFunction) (Object) this;
		}
		return new DensityFunctions.HolderHolder(Holder.direct(mapped));
	}
}
