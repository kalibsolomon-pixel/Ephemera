package com.ephemera.mixin.common.worldgen;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import org.apache.commons.lang3.mutable.MutableDouble;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates per-block {@code new MutableDouble(Double.NaN)} allocations in
 * {@code NoiseBasedAquifer.computeSubstance} and per-lookup capturing {@code computeIfAbsent}
 * lambdas in {@code NoiseBasedAquifer.surfaceLevel(int, int)}. {@code NoiseBasedAquifer}
 * instances are per-chunk and single-threaded.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.Aquifer$NoiseBasedAquifer")
abstract class AquiferFastMixin {
	@Shadow @Final private DensitySampler.Bound surfaceLevel;
	@Shadow @Final private Long2IntMap surfaceLevelCache;

	@Unique
	private final MutableDouble ephemera$barrierNoise = new MutableDouble(Double.NaN);

	@Inject(method = "<init>", at = @At("RETURN"))
	private void ephemera$setSurfaceCacheSentinel(CallbackInfo ci) {
		this.surfaceLevelCache.defaultReturnValue(Integer.MIN_VALUE);
	}

	/**
	 * @author Ephemera
	 * @reason Replaces {@code surfaceLevelCache.computeIfAbsent(key, k -> ...)} capturing lambda
	 *         with a direct single-probe {@code Long2IntMap.get} lookup using a sentinel default.
	 */
	@Overwrite
	private int surfaceLevel(int x, int z) {
		int qx = x & ~3;
		int qz = z & ~3;
		long key = ChunkPos.pack(qx, qz);
		int cached = this.surfaceLevelCache.get(key);
		if (cached != Integer.MIN_VALUE) {
			return cached;
		}
		int value = Mth.floor(this.surfaceLevel.sampleValue(qx, 0, qz));
		this.surfaceLevelCache.put(key, value);
		return value;
	}

	@WrapOperation(
		method = "computeSubstance",
		at = @At(value = "NEW", target = "(D)Lorg/apache/commons/lang3/mutable/MutableDouble;")
	)
	private MutableDouble ephemera$reuseBarrierNoise(double initialValue, Operation<MutableDouble> original) {
		MutableDouble reused = this.ephemera$barrierNoise;
		reused.setValue(initialValue);
		return reused;
	}
}
