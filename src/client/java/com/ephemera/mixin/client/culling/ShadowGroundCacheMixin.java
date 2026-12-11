package com.ephemera.mixin.client.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.culling.FastShadowCache;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EntityRenderer.class)
public abstract class ShadowGroundCacheMixin {
    @Shadow
    private void extractShadowPiece(EntityRenderState state, Level level, float strength,
                                    BlockPos.MutableBlockPos pos, ChunkAccess chunk) {
        throw new AssertionError();
    }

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
            return;
        }
        if (EphemeraCommon.config().entityRendererDirectCache && level == minecraft.level && minecraft.isSameThread()) {
            // Non-full-cube fallback loop runs in-place without allocating a MutableBlockPos or a
            // per-piece CallbackInfo; static full-cube/invisible cells still hit FastShadowCache.extract.
            BlockPos.MutableBlockPos pos = FastShadowCache.fallbackPos();
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    pos.set(x, 0, z);
                    ChunkAccess chunk = level.getChunk(pos);
                    for (int y = y0; y <= y1; y++) {
                        pos.setY(y);
                        if (!FastShadowCache.extract(state, level, pow, pos, chunk)) {
                            this.extractShadowPiece(state, level, pow, pos, chunk);
                        }
                    }
                }
            }
            ci.cancel();
        }
    }
}
