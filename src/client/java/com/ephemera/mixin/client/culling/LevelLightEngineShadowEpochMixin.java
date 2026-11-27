package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.FastShadowCache;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Invalidates client-side shadow brightness/geometry caches whenever the client light engine commits updates. */
@Mixin(LevelLightEngine.class)
public abstract class LevelLightEngineShadowEpochMixin {
    @ModifyReturnValue(method = "runLightUpdates", at = @At("RETURN"))
    private int ephemera$bumpShadowLightEpoch(int updates) {
        if (updates > 0 && RenderSystem.isOnRenderThread()) {
            FastShadowCache.bumpLightEpoch();
        }
        return updates;
    }
}
