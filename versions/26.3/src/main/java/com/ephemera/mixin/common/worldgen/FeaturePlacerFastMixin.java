package com.ephemera.mixin.common.worldgen;

import com.ephemera.engine.worldgen.FeaturePlacementFast263;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.placement.FeaturePlacer;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Delegates MC 26.3's {@link FeaturePlacer#place} to {@link FeaturePlacementFast263}, eliminating
 * per-modifier lambdas, leaf iterators, and intermediate {@code BlockPos} allocations.
 */
@Mixin(FeaturePlacer.class)
abstract class FeaturePlacerFastMixin {
	@Shadow @Final private WorldGenLevel level;
	@Shadow @Final private ChunkGenerator generator;

	/**
	 * @author Ephemera
	 * @reason Zero-lambda recursive fast-path placement with exact vanilla RNG and stack parity.
	 */
	@Overwrite
	private boolean place(PlacedFeature placedFeature, RandomSource random, BlockPos origin, boolean checkBiome) {
		return FeaturePlacementFast263.place(this.level, this.generator, placedFeature, random, origin, checkBiome);
	}
}
