package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.EntityOcclusionManager;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(EntityRenderDispatcher.class)
public abstract class EntityOcclusionMixin {
    @ModifyReturnValue(method = "shouldRender", at = @At("RETURN"))
    private boolean ephemera$occluded(boolean original, @Local(argsOnly = true) Entity entity,
                                      @Local EntityRenderer<?, ?> renderer) {
        return original && !EntityOcclusionManager.cullEntity(entity, renderer);
    }
}
