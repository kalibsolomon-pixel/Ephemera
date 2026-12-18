package com.ephemera.engine.worldgen;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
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
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.BlockPredicateFilter;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.NoiseBasedCountPlacement;
import net.minecraft.world.level.levelgen.placement.NoiseThresholdCountPlacement;
import net.minecraft.world.level.levelgen.placement.OffsetPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementFilter;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.RandomChancePlacement;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import net.minecraft.world.level.levelgen.placement.RepeatingPlacement;
import net.minecraft.world.level.levelgen.placement.SurfaceRelativeThresholdFilter;
import net.minecraft.world.level.levelgen.placement.SurfaceWaterDepthFilter;

/**
 * Zero-stream, zero-lambda recursive placement evaluator for MC 26.3 {@code FeaturePlacer} and
 * {@code PlacedFeature}.
 *
 * <p>Eliminates:
 * <ul>
 *   <li>per-nested-feature {@code new FeaturePlacer} ({@code 2x ArrayList + IntArrayList}) allocations;</li>
 *   <li>per-modifier-step {@code modifiedPositions::add} capturing lambdas and leaf iterators;</li>
 *   <li>intermediate {@code BlockPos} allocations via exact-class fast paths and
 *   {@code InSquarePlacement + HeightRangePlacement/HeightmapPlacement} fusion.</li>
 * </ul>
 *
 * <p>Preserves exact vanilla RNG consumption order (x, z, then y), full modifier evaluation before
 * descending on multi-emit/modded modifiers via per-depth pooled scratch buffers, non-short-circuiting
 * {@code |=} placement results, and {@link SharedConstants#DEBUG_FEATURE_COUNT} tracking.
 */
public final class FeaturePlacementFast263 {
	private static final int MAX_POOLED_DEPTH = 16;
	private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

	private FeaturePlacementFast263() {}

	public static boolean place(WorldGenLevel level, ChunkGenerator generator, PlacedFeature placedFeature,
								RandomSource random, BlockPos origin, boolean checkBiome) {
		Optional<PlacedFeature> topFeature = checkBiome ? Optional.of(placedFeature) : Optional.empty();
		Feature feature = placedFeature.feature().value();
		List<PlacementModifier> placements = placedFeature.placement();
		int count = placements.size();
		if (count == 0) {
			if (SharedConstants.DEBUG_FEATURE_COUNT) {
				FeatureCountTracker.featurePlaced(level.getLevel(), feature, topFeature);
			}
			return feature.place(level, generator, random, origin);
		}
		PlacementContext context = new PlacementContext(level, generator, topFeature);
		Scratch scratch = SCRATCH.get();
		int baseDepth = scratch.depth;
		try {
			return visit(scratch, level, generator, feature, topFeature, context, placements, count, 0, random, origin);
		} finally {
			scratch.depth = baseDepth;
		}
	}

	private static boolean visit(Scratch scratch, WorldGenLevel level, ChunkGenerator generator,
								 Feature feature, Optional<PlacedFeature> topFeature, PlacementContext context,
								 List<PlacementModifier> placements, int count, int idx,
								 RandomSource random, BlockPos pos) {
		if (idx >= count) {
			boolean placed = feature.place(level, generator, random, pos);
			if (SharedConstants.DEBUG_FEATURE_COUNT) {
				FeatureCountTracker.featurePlaced(level.getLevel(), feature, topFeature);
			}
			return placed;
		}

		PlacementModifier mod = placements.get(idx);
		Class<?> cls = mod.getClass();

		// Exact-class InSquarePlacement (+ optional fusion with HeightRangePlacement / HeightmapPlacement).
		if (cls == InSquarePlacement.class) {
			int x = random.nextInt(16) + pos.getX();
			int z = random.nextInt(16) + pos.getZ();
			int nextIdx = idx + 1;
			if (nextIdx < count) {
				PlacementModifier next = placements.get(nextIdx);
				Class<?> nextCls = next.getClass();
				if (nextCls == HeightRangePlacement.class) {
					int y = ((HeightRangePlacement) next).height().sample(random, context.verticalAnchorContext());
					return visit(scratch, level, generator, feature, topFeature, context, placements, count,
						nextIdx + 1, random, new BlockPos(x, y, z));
				}
				if (nextCls == HeightmapPlacement.class) {
					int y = context.getHeight(((HeightmapPlacement) next).heightmap(), x, z);
					if (y > context.getMinY()) {
						return visit(scratch, level, generator, feature, topFeature, context, placements, count,
							nextIdx + 1, random, new BlockPos(x, y, z));
					}
					return false;
				}
			}
			return visit(scratch, level, generator, feature, topFeature, context, placements, count,
				nextIdx, random, new BlockPos(x, pos.getY(), z));
		}

		if (cls == HeightRangePlacement.class) {
			int y = ((HeightRangePlacement) mod).height().sample(random, context.verticalAnchorContext());
			return visit(scratch, level, generator, feature, topFeature, context, placements, count,
				idx + 1, random, pos.atY(y));
		}

		if (cls == HeightmapPlacement.class) {
			int x = pos.getX();
			int z = pos.getZ();
			int y = context.getHeight(((HeightmapPlacement) mod).heightmap(), x, z);
			if (y > context.getMinY()) {
				return visit(scratch, level, generator, feature, topFeature, context, placements, count,
					idx + 1, random, new BlockPos(x, y, z));
			}
			return false;
		}

		if (cls == OffsetPlacement.class) {
			OffsetPlacement off = (OffsetPlacement) mod;
			int dx = off.x().sample(random);
			int dy = off.y().sample(random);
			int dz = off.z().sample(random);
			BlockPos nextPos = pos.offset(dx, dy, dz);
			return visit(scratch, level, generator, feature, topFeature, context, placements, count,
				idx + 1, random, nextPos);
		}

		if (cls == CountPlacement.class || cls == NoiseBasedCountPlacement.class || cls == NoiseThresholdCountPlacement.class) {
			int n = ((RepeatingPlacement) mod).count(random, pos);
			boolean placed = false;
			int nextIdx = idx + 1;
			for (int i = 0; i < n; i++) {
				placed |= visit(scratch, level, generator, feature, topFeature, context, placements, count,
					nextIdx, random, pos);
			}
			return placed;
		}

		if (cls == BiomeFilter.class
			|| cls == BlockPredicateFilter.class
			|| cls == RarityFilter.class
			|| cls == RandomChancePlacement.class
			|| cls == SurfaceRelativeThresholdFilter.class
			|| cls == SurfaceWaterDepthFilter.class) {
			if (((PlacementFilter) mod).shouldPlace(context, random, pos)) {
				return visit(scratch, level, generator, feature, topFeature, context, placements, count,
					idx + 1, random, pos);
			}
			return false;
		}

		// Generic/modded or multi-emit modifier: collect all outputs into a depth-owned buffer first
		// so RNG draws finish before descending (exact vanilla stack parity, safe under nested features).
		int frameDepth = scratch.depth++;
		BufferFrame frame = frameDepth < MAX_POOLED_DEPTH ? scratch.frame(frameDepth) : new BufferFrame();
		ObjectArrayList<BlockPos> buf = frame.list;
		buf.clear();
		try {
			mod.modify(context, random, pos, frame.sink);
			int n = buf.size();
			boolean placed = false;
			int nextIdx = idx + 1;
			for (int i = 0; i < n; i++) {
				placed |= visit(scratch, level, generator, feature, topFeature, context, placements, count,
					nextIdx, random, buf.get(i));
			}
			return placed;
		} finally {
			buf.clear();
			scratch.depth = frameDepth;
		}
	}

	private static final class BufferFrame {
		final ObjectArrayList<BlockPos> list = new ObjectArrayList<>(8);
		final Consumer<BlockPos> sink = list::add;
	}

	private static final class Scratch {
		final BufferFrame[] frames = new BufferFrame[MAX_POOLED_DEPTH];
		int depth;

		BufferFrame frame(int idx) {
			BufferFrame f = frames[idx];
			if (f == null) {
				f = new BufferFrame();
				frames[idx] = f;
			}
			return f;
		}
	}
}
