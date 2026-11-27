package com.ephemera.mixin.common.worldgen;

import net.minecraft.world.level.levelgen.heightproviders.HeightProvider;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes {@code HeightRangePlacement.height} for zero-stream depth-first placement. */
@Mixin(HeightRangePlacement.class)
public interface HeightRangePlacementAccessor {
	@Accessor("height")
	HeightProvider ephemera$height();
}
