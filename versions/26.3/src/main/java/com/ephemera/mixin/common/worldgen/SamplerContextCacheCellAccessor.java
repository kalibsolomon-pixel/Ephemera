package com.ephemera.mixin.common.worldgen;

import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SamplerContext.CacheCell.class)
public interface SamplerContextCacheCellAccessor {
	@Accessor("buffer")
	ScopedDensityBuffer ephemera$getBuffer();

	@Accessor("buffer")
	void ephemera$setBuffer(ScopedDensityBuffer buffer);

	@Accessor("volume")
	void ephemera$setVolume(DensityVolume volume);
}
