package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.BlockStateCullingManager;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LevelExtractor.class)
public abstract class DecorationCullingMixin {
    @ModifyReturnValue(method = "isEntityVisible", at = @At("RETURN"))
    private boolean ephemera$decoration(boolean original, @Local(argsOnly = true) Entity entity) {
        return original && !BlockStateCullingManager.decorationHidden(entity);
    }
}
