package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.DrawDistanceLimits;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The game skips a block entity without a renderer. */
@Mixin(BlockEntityRenderDispatcher.class)
abstract class BlockEntityDrawDistanceMixin {
	@ModifyExpressionValue(
		method = "tryExtractRenderState",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher;getRenderer(Lnet/minecraft/world/level/block/entity/BlockEntity;)Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;"
		)
	)
	private @Nullable BlockEntityRenderer<?, ?> ephemera$inReach(@Nullable BlockEntityRenderer<?, ?> renderer,
			@Local(argsOnly = true) BlockEntity entity, @Local(argsOnly = true) boolean global) {
		return !global && DrawDistanceLimits.hides(entity) && renderer != null && !renderer.shouldRenderOffScreen() ? null : renderer;
	}
}
