package com.ephemera.mixin.common.worldgen;

import com.ephemera.engine.worldgen.BiomeGenBufferScope;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Opens a {@link BiomeGenBufferScope} around {@link ChunkGenerator#doCreateBiomes} so both the
 * chunk's {@code SamplerContext} cache buffers and {@code MultiNoiseBiomeSource}'s 6 climate
 * buffers are returned to {@code pool} before {@link RandomState#releaseDensityBufferPool}.
 * Uses {@code @WrapOperation} rather than {@code @Redirect} so worldgen mods that also hook these
 * calls chain instead of failing to apply; the wrappers run once per chunk, not per sample.
 */
@Mixin(ChunkGenerator.class)
abstract class ChunkGeneratorBiomePoolMixin {
	@WrapOperation(
		method = "doCreateBiomes",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/levelgen/RandomState;acquireDensityBufferPool()Lnet/minecraft/world/level/levelgen/densityfunction/DensityBufferPool;"
		)
	)
	private DensityBufferPool ephemera$enterBiomeBufferScope(RandomState randomState, Operation<DensityBufferPool> original) {
		DensityBufferPool pool = original.call(randomState);
		BiomeGenBufferScope.enter(pool);
		return pool;
	}

	@WrapOperation(
		method = "doCreateBiomes",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/levelgen/densityfunction/SamplerContext$Builder;build()Lnet/minecraft/world/level/levelgen/densityfunction/SamplerContext;"
		)
	)
	private SamplerContext ephemera$recordBiomeSamplerContext(SamplerContext.Builder builder, Operation<SamplerContext> original) {
		SamplerContext ctx = original.call(builder);
		BiomeGenBufferScope.recordContext(ctx);
		return ctx;
	}

	@WrapOperation(
		method = "doCreateBiomes",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/levelgen/RandomState;releaseDensityBufferPool(Lnet/minecraft/world/level/levelgen/densityfunction/DensityBufferPool;)V"
		)
	)
	private void ephemera$releaseBiomeBufferScope(RandomState randomState, DensityBufferPool pool, Operation<Void> original) {
		try {
			BiomeGenBufferScope.exitAndRelease();
		} finally {
			original.call(randomState, pool);
		}
	}
}
