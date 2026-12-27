package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.DormantBlockEntityFilter;
import com.ephemera.render.culling.EntityOcclusionManager;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Culls dormant brushables and occluded block entities on the result of vanilla's first
 * {@code getRenderer} lookup in {@code tryExtractRenderState}: returns {@code null} for culled
 * entities, which vanilla's existing null-renderer check turns into a {@code null} render state.
 * Uses {@code @ModifyExpressionValue} instead of {@code @Redirect} so MixinExtras passes the
 * {@code @Local(argsOnly = true)} arguments directly without generating a per-call
 * {@code LocalBooleanRefImpl} box allocation (eliminates ~414 MB/150s of render-thread churn)
 * and chains cleanly with other mods.
 */
@Mixin(BlockEntityRenderDispatcher.class)
public abstract class BlockEntityOcclusionMixin {
    @ModifyExpressionValue(
        method = "tryExtractRenderState",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher;getRenderer(Lnet/minecraft/world/level/block/entity/BlockEntity;)Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;"
        )
    )
    private @Nullable BlockEntityRenderer<?, ?> ephemera$cullOrLookup(
        @Nullable BlockEntityRenderer<?, ?> renderer,
        @Local(argsOnly = true) BlockEntity entity,
        @Local(argsOnly = true) boolean global
    ) {
        if (renderer != null
                && (DormantBlockEntityFilter.isDormantVanillaBrushable(entity, (BlockEntityRenderDispatcher) (Object) this)
                    || EntityOcclusionManager.cullBlockEntity(entity, global, renderer))) {
            return null;
        }
        return renderer;
    }
}
