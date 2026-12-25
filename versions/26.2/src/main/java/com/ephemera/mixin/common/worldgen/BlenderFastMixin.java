package com.ephemera.mixin.common.worldgen;

import com.ephemera.engine.worldgen.BlenderDensityAccumulator;
import com.ephemera.engine.worldgen.BlendingDataFastAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Eliminates the per-call {@code MutableDouble}, {@code MutableObject}, and capturing lambda
 * allocations inside {@link Blender#blendBiome} and {@link Blender#blendDensity}, while preserving
 * vanilla's exact cell lookup, border tie-breaking, and floating-point blending math.
 */
@Mixin(Blender.class)
abstract class BlenderFastMixin {
	@Shadow @Final private static NormalNoise SHIFT_NOISE;
	@Shadow @Final private static int HEIGHT_BLENDING_RANGE_CELLS;
	@Shadow @Final private Long2ObjectOpenHashMap<BlendingData> heightAndBiomeBlendingData;
	@Shadow @Final private Long2ObjectOpenHashMap<BlendingData> densityBlendingData;

	// Flat biome-column table built once lazily in exact fastIterator order (preserves strict-< tie-breaking).
	@Unique private boolean ephemera$biomeColsReady;
	@Unique private boolean ephemera$biomeColsUnsupported;
	@Unique private int ephemera$biomeColCount;
	@Unique private int[] ephemera$colQX;
	@Unique private int[] ephemera$colQZ;
	@Unique private int[] ephemera$colMinQ;
	@Unique private int[] ephemera$colMaxQ;
	@Unique private List<Holder<Biome>>[] ephemera$colBiomes;
	// 4x4 direct-mapped SHIFT_NOISE cache: one chunk has 16 unique (quartX, quartZ) columns vs ~1,536 calls.
	@Unique private int[] ephemera$shiftX;
	@Unique private int[] ephemera$shiftZ;
	@Unique private double[] ephemera$shiftVal;
	@Unique private int ephemera$shiftValidMask;

	@Unique
	private double ephemera$getDensityAtChunk(int chunkX, int chunkZ, int quartX, int cellY, int quartZ) {
		BlendingData data = this.heightAndBiomeBlendingData.get(ChunkPos.pack(chunkX, chunkZ));
		if (data != null) {
			if (!((Object) data instanceof BlendingDataFastAccess access)) {
				return Double.NaN;
			}
			return access.ephemera$getDensity(
				quartX - QuartPos.fromSection(chunkX), cellY, quartZ - QuartPos.fromSection(chunkZ));
		}
		return Double.MAX_VALUE;
	}

	@Unique
	private double ephemera$getDirectDensity(int quartX, int cellY, int quartZ) {
		int chunkX = QuartPos.toSection(quartX);
		int chunkZ = QuartPos.toSection(quartZ);
		boolean xOnBorder = (quartX & 3) == 0;
		boolean zOnBorder = (quartZ & 3) == 0;
		double value = ephemera$getDensityAtChunk(chunkX, chunkZ, quartX, cellY, quartZ);
		if (Double.isNaN(value)) {
			return Double.NaN;
		}
		if (value == Double.MAX_VALUE) {
			if (xOnBorder && zOnBorder) {
				value = ephemera$getDensityAtChunk(chunkX - 1, chunkZ - 1, quartX, cellY, quartZ);
				if (Double.isNaN(value)) return Double.NaN;
			}
			if (value == Double.MAX_VALUE) {
				if (xOnBorder) {
					value = ephemera$getDensityAtChunk(chunkX - 1, chunkZ, quartX, cellY, quartZ);
					if (Double.isNaN(value)) return Double.NaN;
				}
				if (value == Double.MAX_VALUE && zOnBorder) {
					value = ephemera$getDensityAtChunk(chunkX, chunkZ - 1, quartX, cellY, quartZ);
					if (Double.isNaN(value)) return Double.NaN;
				}
			}
		}
		return value;
	}

	@Inject(method = "blendDensity", at = @At("HEAD"), cancellable = true)
	private void ephemera$fastBlendDensity(DensityFunction.FunctionContext context, double initialDensity,
										   CallbackInfoReturnable<Double> cir) {
		int quartX = QuartPos.fromBlock(context.blockX());
		int cellY = context.blockY() / 8;
		int quartZ = QuartPos.fromBlock(context.blockZ());
		// Exact-cell lookup reads heightAndBiomeBlendingData, so it must run before checking densityBlendingData.
		if (!this.heightAndBiomeBlendingData.isEmpty()) {
			double direct = ephemera$getDirectDensity(quartX, cellY, quartZ);
			if (Double.isNaN(direct)) {
				return; // Companion BlendingDataFastMixin absent: fall back to untouched vanilla.
			}
			if (direct != Double.MAX_VALUE) {
				cir.setReturnValue(direct);
				return;
			}
		}
		if (this.densityBlendingData.isEmpty()) {
			cir.setReturnValue(initialDensity);
			return;
		}
		BlenderDensityAccumulator acc = BlenderDensityAccumulator.resetFor(quartX, cellY, quartZ);
		this.densityBlendingData.forEach(acc);
		if (acc.missingAccess) {
			return; // Companion BlendingDataFastMixin absent: fall back to untouched vanilla.
		}
		if (acc.closestDist == Double.POSITIVE_INFINITY) {
			cir.setReturnValue(initialDensity);
			return;
		}
		double avgDensity = acc.weightedDensity / acc.totalWeight;
		double alpha = Mth.clamp(acc.closestDist / 3.0, 0.0, 1.0);
		cir.setReturnValue(Mth.lerp(alpha, avgDensity, initialDensity));
	}

	@Unique
	@SuppressWarnings("unchecked")
	private void ephemera$initBiomeColumns() {
		int cap = Math.max(16, this.heightAndBiomeBlendingData.size() * 8);
		int[] qx = new int[cap];
		int[] qz = new int[cap];
		int[] minQs = new int[cap];
		int[] maxQs = new int[cap];
		List<Holder<Biome>>[] biomes = new List[cap];
		int count = 0;

		ObjectIterator<Long2ObjectMap.Entry<BlendingData>> it =
			Long2ObjectMaps.fastIterator(this.heightAndBiomeBlendingData);
		while (it.hasNext()) {
			Long2ObjectMap.Entry<BlendingData> entry = it.next();
			BlendingData data = entry.getValue();
			if (data == null) {
				continue;
			}
			if (!((Object) data instanceof BlendingDataFastAccess access)) {
				this.ephemera$biomeColsUnsupported = true;
				this.ephemera$biomeColsReady = true;
				return;
			}
			long chunkKey = entry.getLongKey();
			int baseQX = QuartPos.fromSection(ChunkPos.getX(chunkKey));
			int baseQZ = QuartPos.fromSection(ChunkPos.getZ(chunkKey));
			LevelHeightAccessor area = access.ephemera$areaWithOldGeneration();
			int minQ = QuartPos.fromBlock(area.getMinY());
			int maxQ = QuartPos.fromBlock(area.getMaxY());
			List<List<Holder<Biome>>> columns = access.ephemera$biomes();
			for (int i = 0, n = columns.size(); i < n; i++) {
				List<Holder<Biome>> col = columns.get(i);
				if (col == null) {
					continue;
				}
				if (count == cap) {
					cap <<= 1;
					qx = java.util.Arrays.copyOf(qx, cap);
					qz = java.util.Arrays.copyOf(qz, cap);
					minQs = java.util.Arrays.copyOf(minQs, cap);
					maxQs = java.util.Arrays.copyOf(maxQs, cap);
					biomes = java.util.Arrays.copyOf(biomes, cap);
				}
				qx[count] = baseQX + access.ephemera$cellX(i);
				qz[count] = baseQZ + access.ephemera$cellZ(i);
				minQs[count] = minQ;
				maxQs[count] = maxQ;
				biomes[count] = col;
				count++;
			}
		}
		this.ephemera$colQX = qx;
		this.ephemera$colQZ = qz;
		this.ephemera$colMinQ = minQs;
		this.ephemera$colMaxQ = maxQs;
		this.ephemera$colBiomes = biomes;
		this.ephemera$biomeColCount = count;
		this.ephemera$biomeColsReady = true;
	}

	@Unique
	private double ephemera$shiftNoise(int quartX, int quartZ) {
		int[] sx = this.ephemera$shiftX;
		if (sx == null) {
			sx = new int[16];
			this.ephemera$shiftX = sx;
			this.ephemera$shiftZ = new int[16];
			this.ephemera$shiftVal = new double[16];
		}
		int slot = (quartX & 3) | ((quartZ & 3) << 2);
		int bit = 1 << slot;
		if ((this.ephemera$shiftValidMask & bit) != 0 && sx[slot] == quartX && this.ephemera$shiftZ[slot] == quartZ) {
			return this.ephemera$shiftVal[slot];
		}
		double v = SHIFT_NOISE.getValue((double) quartX, 0.0, (double) quartZ) * 12.0;
		sx[slot] = quartX;
		this.ephemera$shiftZ[slot] = quartZ;
		this.ephemera$shiftVal[slot] = v;
		this.ephemera$shiftValidMask |= bit;
		return v;
	}

	@Inject(method = "blendBiome", at = @At("HEAD"), cancellable = true)
	private void ephemera$fastBlendBiome(int quartX, int quartY, int quartZ,
										 CallbackInfoReturnable<@Nullable Holder<Biome>> cir) {
		if (this.heightAndBiomeBlendingData.isEmpty()) {
			cir.setReturnValue(null);
			return;
		}
		if (!this.ephemera$biomeColsReady) {
			ephemera$initBiomeColumns();
		}
		if (this.ephemera$biomeColsUnsupported) {
			return; // Companion BlendingDataFastMixin absent: fall back to untouched vanilla.
		}
		int n = this.ephemera$biomeColCount;
		if (n == 0) {
			cir.setReturnValue(null);
			return;
		}
		int range = HEIGHT_BLENDING_RANGE_CELLS;
		float rangeSq = (float) range * (float) range;
		float bestDistSq = Float.POSITIVE_INFINITY;
		Holder<Biome> closestBiome = null;

		int[] qx = this.ephemera$colQX;
		int[] qz = this.ephemera$colQZ;
		int[] minQs = this.ephemera$colMinQ;
		int[] maxQs = this.ephemera$colMaxQ;
		List<Holder<Biome>>[] biomes = this.ephemera$colBiomes;
		for (int i = 0; i < n; i++) {
			int minQ = minQs[i];
			if (quartY < minQ || quartY > maxQs[i]) {
				continue;
			}
			float dx = (float) (quartX - qx[i]);
			float dz = (float) (quartZ - qz[i]);
			float distSq = dx * dx + dz * dz;
			if (distSq <= rangeSq && distSq < bestDistSq) {
				Holder<Biome> biome = biomes[i].get(quartY - minQ);
				if (biome != null) {
					bestDistSq = distSq;
					closestBiome = biome;
				}
			}
		}

		if (bestDistSq == Float.POSITIVE_INFINITY) {
			cir.setReturnValue(null);
			return;
		}
		double closestDist = (double) (float) Math.sqrt(bestDistSq);
		double shift = ephemera$shiftNoise(quartX, quartZ);
		double blended = Mth.clamp((closestDist + shift) / (double) (range + 1), 0.0, 1.0);
		cir.setReturnValue(blended > 0.5 ? null : closestBiome);
	}
}
