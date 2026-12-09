package com.ephemera.mixin.common.worldgen;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.levelgen.SurfaceSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(SurfaceSystem.class)
abstract class SurfaceSystemFastMixin {
	@WrapWithCondition(
		method = "buildSurface",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/chunk/BlockColumn;setBlock(ILnet/minecraft/world/level/block/state/BlockState;)V"
		)
	)
	private boolean ephemera$skipNoOpSurfaceSetBlock(
		BlockColumn column, int y, BlockState newState,
		@Local(ordinal = 0) BlockState currentState
	) {
		return newState != currentState || !newState.getFluidState().isEmpty();
	}
}
