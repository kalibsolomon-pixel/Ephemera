package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.FastShadowCache;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EntityRenderer.class)
public abstract class ShadowGroundCacheMixin {
    @Inject(
        method = "extractShadow",
        at = @At(value = "NEW", target = "Lnet/minecraft/core/BlockPos$MutableBlockPos;"),
        cancellable = true
    )
    private void ephemera$wholeShadowCache(
        EntityRenderState state,
        Minecraft minecraft,
        Level level,
        CallbackInfo ci,
        @Local(ordinal = 0) float shadowRadius,
        @Local(ordinal = 1) float pow,
        @Local(ordinal = 0) int x0,
        @Local(ordinal = 1) int x1,
        @Local(ordinal = 2) int z0,
        @Local(ordinal = 3) int z1,
        @Local(ordinal = 4) int y0,
        @Local(ordinal = 5) int y1
    ) {
        if (FastShadowCache.tryExtractWholeShadow(state, level, shadowRadius, pow, x0, x1, y0, y1, z0, z1)) {
            ci.cancel();
        }
    }

    @Inject(method = "extractShadowPiece", at = @At("HEAD"), cancellable = true)
    private void ephemera$ground(EntityRenderState state, Level level, float strength,
                                 BlockPos.MutableBlockPos pos, ChunkAccess chunk, CallbackInfo ci) {
        if (FastShadowCache.extract(state, level, strength, pos, chunk)) ci.cancel();
    }
}
