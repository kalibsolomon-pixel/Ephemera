package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.DormantBlockEntityFilter;
import com.ephemera.render.culling.EntityOcclusionManager;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Culls dormant brushables and occluded block entities inside vanilla's own first
 * {@code getRenderer} lookup of {@code tryExtractRenderState}: returns {@code null} for culled
 * entities, which vanilla's existing null-renderer check turns into a {@code null} render state.
 * Using {@code @Redirect} removes both the redundant second {@code getRenderer} lookup and any
 * per-call {@code CallbackInfoReturnable} or {@code Operation} varargs allocation.
 */
@Mixin(BlockEntityRenderDispatcher.class)
public abstract class BlockEntityOcclusionMixin {
    @Redirect(
        method = "tryExtractRenderState",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher;getRenderer(Lnet/minecraft/world/level/block/entity/BlockEntity;)Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;"
        )
    )
    private BlockEntityRenderer<?, ?> ephemera$cullOrLookup(
        BlockEntityRenderDispatcher dispatcher,
        BlockEntity entity,
        @Local(argsOnly = true) boolean global
    ) {
        BlockEntityRenderer<?, ?> renderer = dispatcher.getRenderer(entity);
        if (renderer != null
                && (DormantBlockEntityFilter.isDormantVanillaBrushable(entity, dispatcher)
                    || EntityOcclusionManager.cullBlockEntity(entity, global, renderer))) {
            return null;
        }
        return renderer;
    }
}
