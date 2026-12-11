package com.ephemera.mixin.common.worldgen;

import com.ephemera.engine.worldgen.FeaturePlacementFast263;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * Avoids allocating {@code new FeaturePlacer} (2 {@code ArrayList}s + {@code IntArrayList}) on
 * every nested {@link PlacedFeature#place} call (trees, flower/grass patches, selector features).
 */
@Mixin(PlacedFeature.class)
abstract class PlacedFeatureFastMixin {
	/**
	 * @author Ephemera
	 * @reason Evaluates nested placed features directly without constructing a throwaway FeaturePlacer.
	 */
	@Overwrite
	public boolean place(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin) {
		return FeaturePlacementFast263.place(level, generator, (PlacedFeature) (Object) this, random, origin, false);
	}
}
