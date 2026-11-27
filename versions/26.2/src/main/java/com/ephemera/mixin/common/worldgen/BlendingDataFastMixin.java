package com.ephemera.mixin.common.worldgen;

import com.ephemera.engine.worldgen.BlenderDensityAccumulator;
import com.ephemera.engine.worldgen.BlendingDataFastAccess;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Exposes {@link BlendingData}'s biome columns, densities, and cell offsets to {@link BlenderFastMixin}. */
@Mixin(BlendingData.class)
abstract class BlendingDataFastMixin implements BlendingDataFastAccess {
	@Shadow @Final private LevelHeightAccessor areaWithOldGeneration;
	@Shadow @Final private List<List<Holder<Biome>>> biomes;
	@Shadow @Final private transient double[][] densities;

	@Shadow
	private static int getX(int index) {
		throw new AssertionError();
	}

	@Shadow
	private static int getZ(int index) {
		throw new AssertionError();
	}

	@Shadow
	private int getColumnMinY() {
		throw new AssertionError();
	}

	@Shadow
	private int cellCountPerColumn() {
		throw new AssertionError();
	}

	@Shadow
	protected abstract double getDensity(int x, int y, int z);

	@Override
	public LevelHeightAccessor ephemera$areaWithOldGeneration() {
		return this.areaWithOldGeneration;
	}

	@Override
	public List<List<Holder<Biome>>> ephemera$biomes() {
		return this.biomes;
	}

	@Override
	public int ephemera$cellX(int index) {
		return getX(index);
	}

	@Override
	public int ephemera$cellZ(int index) {
		return getZ(index);
	}

	@Override
	public double ephemera$getDensity(int cellX, int cellY, int cellZ) {
		return this.getDensity(cellX, cellY, cellZ);
	}

	@Override
	public void ephemera$accumulateDensities(int baseQX, int baseQZ, int minCellY, int maxCellY, BlenderDensityAccumulator acc) {
		int minY = this.getColumnMinY();
		int start = Math.max(0, minCellY - minY);
		int end = Math.min(this.cellCountPerColumn(), maxCellY - minY);
		double[][] cols = this.densities;
		for (int i = 0, len = cols.length; i < len; i++) {
			double[] col = cols[i];
			if (col != null) {
				int x = baseQX + getX(i);
				int z = baseQZ + getZ(i);
				for (int yIdx = start; yIdx < end; yIdx++) {
					acc.consume(x, yIdx + minY, z, col[yIdx] * 0.1);
				}
			}
		}
	}
}
