package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.DormantBlockEntityFilter;
import com.ephemera.render.culling.EntityOcclusionManager;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** The game skips a block entity without a renderer. These versions do not say which ones are drawn everywhere. */
@Mixin(BlockEntityRenderDispatcher.class)
abstract class BlockEntityOcclusionMixin {
	@Redirect(
		method = "tryExtractRenderState",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher;getRenderer(Lnet/minecraft/world/level/block/entity/BlockEntity;)Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;"
		)
	)
	private BlockEntityRenderer<?, ?> ephemera$cullOrLookup(BlockEntityRenderDispatcher dispatcher, BlockEntity entity) {
		BlockEntityRenderer<?, ?> renderer = dispatcher.getRenderer(entity);
		return renderer != null && (DormantBlockEntityFilter.isDormantVanillaBrushable(entity, dispatcher)
			|| EntityOcclusionManager.cullBlockEntity(entity, false, renderer)) ? null : renderer;
	}
}
