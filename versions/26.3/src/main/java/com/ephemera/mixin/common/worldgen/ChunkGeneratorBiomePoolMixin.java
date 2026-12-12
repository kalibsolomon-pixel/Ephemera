package com.ephemera.mixin.common.worldgen;

import com.ephemera.engine.worldgen.BiomeGenBufferScope;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Opens a {@link BiomeGenBufferScope} around {@link ChunkGenerator#doCreateBiomes} so both the
 * chunk's {@code SamplerContext} cache buffers and {@code MultiNoiseBiomeSource}'s 6 climate
 * buffers are returned to {@code pool} before {@link RandomState#releaseDensityBufferPool}.
 */
@Mixin(ChunkGenerator.class)
abstract class ChunkGeneratorBiomePoolMixin {
	@Redirect(
		method = "doCreateBiomes",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/levelgen/RandomState;acquireDensityBufferPool()Lnet/minecraft/world/level/levelgen/densityfunction/DensityBufferPool;"
		)
	)
	private DensityBufferPool ephemera$enterBiomeBufferScope(RandomState randomState) {
		DensityBufferPool pool = randomState.acquireDensityBufferPool();
		BiomeGenBufferScope.enter(pool);
		return pool;
	}

	@Redirect(
		method = "doCreateBiomes",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/levelgen/densityfunction/SamplerContext$Builder;build()Lnet/minecraft/world/level/levelgen/densityfunction/SamplerContext;"
		)
	)
	private SamplerContext ephemera$recordBiomeSamplerContext(SamplerContext.Builder builder) {
		SamplerContext ctx = builder.build();
		BiomeGenBufferScope.recordContext(ctx);
		return ctx;
	}

	@Redirect(
		method = "doCreateBiomes",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/levelgen/RandomState;releaseDensityBufferPool(Lnet/minecraft/world/level/levelgen/densityfunction/DensityBufferPool;)V"
		)
	)
	private void ephemera$releaseBiomeBufferScope(RandomState randomState, DensityBufferPool pool) {
		try {
			BiomeGenBufferScope.exitAndRelease(pool);
		} finally {
			randomState.releaseDensityBufferPool(pool);
		}
	}
}
