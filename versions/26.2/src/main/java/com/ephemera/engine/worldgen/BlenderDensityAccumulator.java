package com.ephemera.engine.worldgen;

import it.unimi.dsi.fastutil.longs.LongObjectBiConsumer;
import net.minecraft.core.QuartPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.blending.BlendingData;

/**
 * Reusable per-thread accumulator for MC 26.2 {@code Blender.blendDensity}, eliminating the three
 * {@code MutableDouble}s and two capturing lambdas allocated on every {@code blendDensity} call.
 *
 * <p>Matches vanilla's exact double-precision distance, quartic inverse-distance weighting, and
 * {@code [baseQX - 2, baseQX + 6]} chunk bounds pruning.
 */
public final class BlenderDensityAccumulator implements LongObjectBiConsumer<BlendingData> {
	private static final ThreadLocal<BlenderDensityAccumulator> THREAD_LOCAL =
		ThreadLocal.withInitial(BlenderDensityAccumulator::new);

	private int quartX;
	private int cellY;
	private int quartZ;
	public double totalWeight;
	public double weightedDensity;
	public double closestDist;
	public boolean missingAccess;

	public static BlenderDensityAccumulator resetFor(int quartX, int cellY, int quartZ) {
		BlenderDensityAccumulator acc = THREAD_LOCAL.get();
		acc.quartX = quartX;
		acc.cellY = cellY;
		acc.quartZ = quartZ;
		acc.totalWeight = 0.0;
		acc.weightedDensity = 0.0;
		acc.closestDist = Double.POSITIVE_INFINITY;
		acc.missingAccess = false;
		return acc;
	}

	@Override
	public void accept(long chunkKey, BlendingData data) {
		if (data == null || this.missingAccess) {
			return;
		}
		if (!((Object) data instanceof BlendingDataFastAccess access)) {
			this.missingAccess = true;
			return;
		}
		int baseQX = QuartPos.fromSection(ChunkPos.getX(chunkKey));
		int baseQZ = QuartPos.fromSection(ChunkPos.getZ(chunkKey));
		// Coarse chunk AABB reject: all cell offsets lie in [0, 4] and density radius is 2.0.
		if (this.quartX < baseQX - 2 || this.quartX > baseQX + 6
			|| this.quartZ < baseQZ - 2 || this.quartZ > baseQZ + 6) {
			return;
		}
		access.ephemera$accumulateDensities(
			baseQX, baseQZ, this.cellY - 1, this.cellY + 1, this);
	}

	public void consume(int x, int y, int z, double density) {
		double dist = Mth.length(
			(double) (this.quartX - x),
			(double) ((this.cellY - y) * 2),
			(double) (this.quartZ - z));
		if (dist > 2.0) {
			return;
		}
		if (dist < this.closestDist) {
			this.closestDist = dist;
		}
		double weight = 1.0 / (dist * dist * dist * dist);
		this.weightedDensity += density * weight;
		this.totalWeight += weight;
	}
}
