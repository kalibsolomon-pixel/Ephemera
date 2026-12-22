package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.DrawDistanceLimits;
import net.minecraft.client.renderer.entity.EntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Every renderer passes its name tag distance through the final five-argument overload. */
@Mixin(EntityRenderer.class)
abstract class NameTagDistanceMixin {
	@ModifyVariable(method = "extractNameTags(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/entity/state/EntityRenderState;FDD)V",
		at = @At("HEAD"), argsOnly = true, ordinal = 0)
	private double ephemera$limitNameTags(double distance) {
		return DrawDistanceLimits.nameTagDistance(distance);
	}
}
