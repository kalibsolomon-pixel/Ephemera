package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.DrawDistanceLimits;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(EntityRenderer.class)
abstract class NameTagDistanceMixin {
	@WrapOperation(method = "extractRenderState", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/entity/EntityRenderer;shouldShowName(Lnet/minecraft/world/entity/Entity;D)Z"))
	private boolean ephemera$limitNameTags(EntityRenderer<?, ?> renderer, Entity entity, double distanceSq, Operation<Boolean> original) {
		double limit = DrawDistanceLimits.nameTagDistance(64);
		return distanceSq < limit * limit && original.call(renderer, entity, distanceSq);
	}
}
