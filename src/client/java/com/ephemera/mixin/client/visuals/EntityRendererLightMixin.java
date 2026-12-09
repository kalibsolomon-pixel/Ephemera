package com.ephemera.mixin.client.visuals;

import com.ephemera.visuals.DynamicLightTracker;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Every entity, held item, and first-person hand resolves its light through this method
 * (EntityRenderDispatcher delegates here), so one hook covers all of them without allocating a
 * {@code CallbackInfoReturnable}.
 */
@Mixin(EntityRenderer.class)
public abstract class EntityRendererLightMixin {
	@ModifyReturnValue(method = "getPackedLightCoords", at = @At("RETURN"))
	private int ephemera$dynamicLight(int base, @Local(argsOnly = true) Entity entity, @Local(argsOnly = true) float partialTick) {
		return DynamicLightTracker.apply(entity, base, partialTick);
	}
}
