package com.ephemera.mixin.common.worldgen;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.placement.RepeatingPlacement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Exposes protected {@code RepeatingPlacement.count(RandomSource, BlockPos)} for zero-stream placement. */
@Mixin(RepeatingPlacement.class)
public interface RepeatingPlacementInvoker {
	@Invoker("count")
	int ephemera$count(RandomSource random, BlockPos pos);
}
