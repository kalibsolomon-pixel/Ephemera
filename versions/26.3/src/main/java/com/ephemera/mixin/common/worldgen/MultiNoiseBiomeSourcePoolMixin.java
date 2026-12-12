package com.ephemera.mixin.common.worldgen;

import com.ephemera.engine.worldgen.BiomeGenBufferScope;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Acquires the 6 temporary climate {@link DensityBuffer}s in
 * {@link MultiNoiseBiomeSource#createResolverForChunk} from the active
 * {@link BiomeGenBufferScope} pool when running inside {@code ChunkGenerator.doCreateBiomes}
 * (~85 MB / 8s fewer unpooled {@code float[]} allocations), falling back to
 * {@link DensityBuffer#createUnpooled(int)} for any external caller.
 */
@Mixin(MultiNoiseBiomeSource.class)
abstract class MultiNoiseBiomeSourcePoolMixin {
	@Redirect(
		method = "createResolverForChunk",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/levelgen/densityfunction/DensityBuffer;createUnpooled(I)Lnet/minecraft/world/level/levelgen/densityfunction/DensityBuffer;"
		),
		require = 6,
		allow = 6
	)
	private DensityBuffer ephemera$acquirePooledClimateBuffer(int size) {
		return BiomeGenBufferScope.acquireOrUnpooled(size);
	}
}
