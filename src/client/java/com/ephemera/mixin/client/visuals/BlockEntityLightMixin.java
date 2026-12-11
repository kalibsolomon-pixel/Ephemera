package com.ephemera.mixin.client.visuals;

import com.ephemera.visuals.DynamicLightTracker;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Applies Ephemera's dynamic and unified held world lighting to block entities (including double
 * chests and brushable blocks, whose renderers overwrite {@code lightCoords} after
 * {@code extractBase}) at {@link BlockEntityRenderDispatcher#tryExtractRenderState} RETURN with
 * zero {@code CallbackInfo} allocation. Stands down automatically under external shader packs and
 * competing dynamic-light mods.
 */
@Mixin(BlockEntityRenderDispatcher.class)
public abstract class BlockEntityLightMixin {
	@ModifyReturnValue(method = "tryExtractRenderState", at = @At("RETURN"))
	private <S extends BlockEntityRenderState> S ephemera$applyDynamicLight(
			S state,
			@Local(argsOnly = true) BlockEntity blockEntity,
			@Local(argsOnly = true) float partialTick) {
		if (state == null || !DynamicLightTracker.hasActiveEmitters() || blockEntity == null || blockEntity.getLevel() == null) {
			return state;
		}
		BlockPos pos = state.blockPos;
		if (pos != null) {
			state.lightCoords = DynamicLightTracker.applyAt(
				pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, state.lightCoords, partialTick);
		}
		return state;
	}
}
