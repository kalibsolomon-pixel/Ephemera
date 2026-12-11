package com.ephemera.mixin.common.worldgen;

import it.unimi.dsi.fastutil.ints.IntList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.FeatureCountTracker;
import net.minecraft.world.level.levelgen.placement.FeaturePlacer;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Eliminates the per-modifier-step {@code modifiedPositions::add} capturing lambda allocation and
 * the per-leaf {@code ArrayList$Itr} allocation in MC 26.3's {@link FeaturePlacer#place} while
 * preserving exact vanilla modifier stack ordering, RNG consumption, non-short-circuiting
 * {@code |=} placement result accumulation, and {@link SharedConstants#DEBUG_FEATURE_COUNT} hooks.
 */
@Mixin(FeaturePlacer.class)
abstract class FeaturePlacerFastMixin {
	@Shadow @Final private WorldGenLevel level;
	@Shadow @Final private ChunkGenerator generator;
	@Shadow @Final private List<BlockPos> positions;
	@Shadow @Final private IntList modifierIndices;
	@Shadow @Final private List<BlockPos> modifiedPositions;

	@Unique private Consumer<BlockPos> ephemera$sink;

	/**
	 * @author Ephemera
	 * @reason Reuses one cached Consumer sink per FeaturePlacer and indexed leaf iteration instead of
	 * allocating a bound method-reference lambda on every placement modifier step.
	 */
	@Overwrite
	private boolean place(PlacedFeature placedFeature, RandomSource random, BlockPos origin, boolean checkBiome) {
		Optional<PlacedFeature> topFeature = checkBiome ? Optional.of(placedFeature) : Optional.empty();
		PlacementContext context = new PlacementContext(this.level, this.generator, topFeature);
		Feature feature = placedFeature.feature().value();
		List<PlacementModifier> placements = placedFeature.placement();
		int placementCount = placements.size();
		if (placementCount == 0) {
			if (SharedConstants.DEBUG_FEATURE_COUNT) {
				FeatureCountTracker.featurePlaced(this.level.getLevel(), feature, topFeature);
			}
			return feature.place(this.level, this.generator, random, origin);
		}
		Consumer<BlockPos> sink = this.ephemera$sink;
		if (sink == null) {
			sink = this.modifiedPositions::add;
			this.ephemera$sink = sink;
		}
		List<BlockPos> posStack = this.positions;
		IntList idxStack = this.modifierIndices;
		List<BlockPos> modified = this.modifiedPositions;

		boolean placed = false;
		posStack.add(origin);
		idxStack.add(0);
		while (!posStack.isEmpty()) {
			BlockPos currentPos = posStack.removeLast();
			int modIdx = idxStack.removeInt(idxStack.size() - 1);
			placements.get(modIdx).modify(context, random, currentPos, sink);
			int nextIdx = modIdx + 1;
			int modCount = modified.size();
			if (nextIdx < placementCount) {
				for (int j = modCount - 1; j >= 0; j--) {
					posStack.add(modified.get(j));
					idxStack.add(nextIdx);
				}
			} else {
				for (int j = 0; j < modCount; j++) {
					placed |= feature.place(this.level, this.generator, random, modified.get(j));
					if (SharedConstants.DEBUG_FEATURE_COUNT) {
						FeatureCountTracker.featurePlaced(this.level.getLevel(), feature, topFeature);
					}
				}
			}
			modified.clear();
		}
		return placed;
	}
}
