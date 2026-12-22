package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.EntityOcclusionManager;
import com.ephemera.render.culling.VisibilityBounds;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.phys.AABB;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(EntityRenderDispatcher.class)
public abstract class EntityOcclusionMixin {
    @ModifyExpressionValue(method = "shouldRender", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;getRenderer(Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/client/renderer/entity/EntityRenderer;"))
    private EntityRenderer<?, ?> ephemera$beginVisibility(EntityRenderer<?, ?> renderer, @Local(argsOnly = true) Entity entity) {
        VisibilityBounds.begin(renderer, entity);
        return renderer;
    }

    @ModifyReturnValue(method = "shouldRender", at = @At("RETURN"))
    private boolean ephemera$occluded(boolean original, @Local(argsOnly = true) Entity entity,
                                      @Local EntityRenderer<?, ?> renderer) {
        AABB current = VisibilityBounds.take(renderer, entity);
        return original && !EntityOcclusionManager.cullEntity(entity, renderer, current);
    }
}
