package com.ephemera.mixin.common.worldgen;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.worldgen.OreFeatureScratch;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BulkSectionAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.feature.BlockReplacement;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.BitSet;
import java.util.List;
import java.util.RandomAccess;
import java.util.function.Function;

/**
 * Eliminates the per-block × per-target capturing lambda ({@code bulkSectionAccess::getBlockState})
 * and per-vein {@code double[size * 4]} / {@code BitSet} / {@code ArrayList$Itr} allocations inside
 * MC 26.3 {@link OreFeature#doPlace}. Preserves exact vanilla RNG draws, floating-point math,
 * virtual {@link AbstractOreFeature#canPlaceOre} dispatch, and {@link BulkSectionAccess} teardown.
 */
@Mixin(OreFeature.class)
public abstract class OreFeatureFastMixin extends AbstractOreFeature {
	protected OreFeatureFastMixin(List<BlockReplacement> targetStates, int size, float discardChanceOnAirExposure) {
		super(targetStates, size, discardChanceOnAirExposure);
	}

	@Inject(method = "doPlace", at = @At("HEAD"), cancellable = true)
	private void ephemera$fastDoPlace(WorldGenLevel level, RandomSource random,
									  double x0, double x1, double z0, double z1, double y0, double y1,
									  int xStart, int yStart, int zStart, int sizeXZ, int sizeY,
									  CallbackInfoReturnable<Boolean> cir) {
		if (!EphemeraCommon.config().engineFastWorldgenNoise) {
			return;
		}
		int size = this.size;
		OreFeatureScratch scratch = OreFeatureScratch.tryLease();
		try {
			BitSet placedBits = scratch != null
				? scratch.acquireBitSet(sizeXZ, sizeY)
				: new BitSet(sizeXZ * sizeY * sizeXZ);
			double[] centers = scratch != null
				? scratch.acquireCoords(size)
				: new double[size * 4];
			// Keep MutableBlockPos invocation-local so modded ensureCanWrite/RuleTest callbacks cannot retain it.
			BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

			for (int i = 0; i < size; i++) {
				float t = (float) i / (float) size;
				double cx = Mth.lerp((double) t, x0, x1);
				double cy = Mth.lerp((double) t, y0, y1);
				double cz = Mth.lerp((double) t, z0, z1);
				double scale = random.nextDouble() * (double) size / 16.0;
				double radius = ((double) (Mth.sin((double) ((float) Math.PI * t)) + 1.0F) * scale + 1.0) / 2.0;
				int base = i * 4;
				centers[base] = cx;
				centers[base + 1] = cy;
				centers[base + 2] = cz;
				centers[base + 3] = radius;
			}

			for (int i = 0; i < size - 1; i++) {
				int ib = i * 4;
				if (centers[ib + 3] <= 0.0) {
					continue;
				}
				for (int j = i + 1; j < size; j++) {
					int jb = j * 4;
					if (centers[jb + 3] <= 0.0) {
						continue;
					}
					double dx = centers[ib] - centers[jb];
					double dy = centers[ib + 1] - centers[jb + 1];
					double dz = centers[ib + 2] - centers[jb + 2];
					double dr = centers[ib + 3] - centers[jb + 3];
					if (dr * dr > dx * dx + dy * dy + dz * dz) {
						if (dr > 0.0) {
							centers[jb + 3] = -1.0;
						} else {
							centers[ib + 3] = -1.0;
						}
					}
				}
			}

			int placedCount = 0;
			List<BlockReplacement> targets = this.targetStates;
			boolean randomAccess = targets instanceof RandomAccess;

			try (BulkSectionAccess sectionAccess = new BulkSectionAccess(level)) {
				// Hoisted once per vein instead of allocating a capturing lambda per block × per target.
				Function<BlockPos, BlockState> blockGetter = sectionAccess::getBlockState;

				for (int i = 0; i < size; i++) {
					int ib = i * 4;
					double r = centers[ib + 3];
					if (r < 0.0) {
						continue;
					}
					double cx = centers[ib];
					double cy = centers[ib + 1];
					double cz = centers[ib + 2];
					int minX = Math.max(Mth.floor(cx - r), xStart);
					int minY = Math.max(Mth.floor(cy - r), yStart);
					int minZ = Math.max(Mth.floor(cz - r), zStart);
					int maxX = Math.max(Mth.floor(cx + r), minX);
					int maxY = Math.max(Mth.floor(cy + r), minY);
					int maxZ = Math.max(Mth.floor(cz + r), minZ);

					for (int x = minX; x <= maxX; x++) {
						double nx = ((double) x + 0.5 - cx) / r;
						double nx2 = nx * nx;
						if (!(nx2 < 1.0)) {
							continue;
						}
						for (int y = minY; y <= maxY; y++) {
							double ny = ((double) y + 0.5 - cy) / r;
							double nxy2 = nx2 + ny * ny;
							if (!(nxy2 < 1.0)) {
								continue;
							}
							for (int z = minZ; z <= maxZ; z++) {
								double nz = ((double) z + 0.5 - cz) / r;
								if (!(nxy2 + nz * nz < 1.0) || level.isOutsideBuildHeight(y)) {
									continue;
								}
								int bitIndex = (x - xStart) + (y - yStart) * sizeXZ + (z - zStart) * sizeXZ * sizeY;
								if (placedBits.get(bitIndex)) {
									continue;
								}
								placedBits.set(bitIndex);
								mutablePos.set(x, y, z);
								if (!level.ensureCanWrite(mutablePos)) {
									continue;
								}
								LevelChunkSection section = sectionAccess.getSection(mutablePos);
								if (section == null) {
									continue;
								}
								int rx = SectionPos.sectionRelative(x);
								int ry = SectionPos.sectionRelative(y);
								int rz = SectionPos.sectionRelative(z);
								BlockState current = section.getBlockState(rx, ry, rz);
								if (randomAccess) {
									for (int tIdx = 0, targetCount = targets.size(); tIdx < targetCount; tIdx++) {
										BlockReplacement target = targets.get(tIdx);
										if (this.canPlaceOre(current, blockGetter, random, target, mutablePos)) {
											section.setBlockState(rx, ry, rz, target.state(), false);
											placedCount++;
											break;
										}
									}
								} else {
									for (BlockReplacement target : targets) {
										if (this.canPlaceOre(current, blockGetter, random, target, mutablePos)) {
											section.setBlockState(rx, ry, rz, target.state(), false);
											placedCount++;
											break;
										}
									}
								}
							}
						}
					}
				}
			}

			cir.setReturnValue(placedCount > 0);
		} finally {
			if (scratch != null) {
				scratch.release();
			}
		}
	}
}
