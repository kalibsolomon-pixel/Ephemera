package com.ephemera.mixin.client.terrain;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCopy;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Slice;

@Mixin(FluidRenderer.class)
public abstract class FluidRendererNeighborPosMixin {
	@Unique
	private static final ThreadLocal<BlockPos.MutableBlockPos> EPHEMERA_NEIGHBOR_POS =
		ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
	@Unique
	private static final boolean EPHEMERA_CLEAN_SECTION_READS =
		!ClientMixinIntrospection.hasForeignMixins(RenderSectionRegion.class)
			&& !ClientMixinIntrospection.hasForeignMixins(SectionCopy.class);

	// Before the first face test, all six relative() results feed directly into getBlockState.
	// RenderSectionRegion and SectionCopy only read their coordinates. Fabric handlers receive the
	// original block position at tesselate HEAD and can supply their own reader to the default path.
	@WrapOperation(
		method = "tesselate",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/core/BlockPos;relative(Lnet/minecraft/core/Direction;)Lnet/minecraft/core/BlockPos;"),
		slice = @Slice(to = @At(value = "INVOKE", ordinal = 0,
			target = "Lnet/minecraft/client/renderer/block/FluidRenderer;shouldRenderFace(Lnet/minecraft/world/level/material/FluidState;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/Direction;Lnet/minecraft/world/level/material/FluidState;)Z")),
		require = 6,
		allow = 6
	)
	private BlockPos ephemera$neighborPos(BlockPos pos, Direction direction, Operation<BlockPos> original,
			@Local(argsOnly = true) BlockAndTintGetter level) {
		if (EPHEMERA_CLEAN_SECTION_READS && level != null && level.getClass() == RenderSectionRegion.class
				&& (pos.getClass() == BlockPos.class || pos.getClass() == BlockPos.MutableBlockPos.class)) {
			return EPHEMERA_NEIGHBOR_POS.get().setWithOffset(pos, direction);
		}
		return original.call(pos, direction);
	}
}
