package com.ephemera.mixin.common.worldgen;

import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.levelgen.placement.RandomOffsetPlacement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes {@code RandomOffsetPlacement} spread providers for zero-stream depth-first placement. */
@Mixin(RandomOffsetPlacement.class)
public interface RandomOffsetPlacementAccessor {
	@Accessor("xzSpread")
	IntProvider ephemera$xzSpread();

	@Accessor("ySpread")
	IntProvider ephemera$ySpread();
}
