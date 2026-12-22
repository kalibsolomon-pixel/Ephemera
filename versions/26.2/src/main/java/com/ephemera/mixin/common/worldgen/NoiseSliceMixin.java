package com.ephemera.mixin.common.worldgen;

import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

@Mixin(NoiseChunk.NoiseInterpolator.class)
abstract class NoiseSliceMixin {
	/**
	 * @author Ephemera
	 * @reason The rectangular allocation already constructs every zero-filled row.
	 */
	@Overwrite
	private double[][] allocateSlice(int height, int width) {
		return new double[width + 1][height + 1];
	}
}
