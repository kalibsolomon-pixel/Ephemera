package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.DrawDistanceLimits;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Apart from the occlusion hooks, so the limits also work next to mods that replace those. Runs before them. */
@Mixin(value = EntityRenderDispatcher.class, priority = 900)
abstract class EntityDrawDistanceMixin {
	@ModifyReturnValue(method = "shouldRender", at = @At("RETURN"))
	private boolean ephemera$inReach(boolean original, @Local(argsOnly = true) Entity entity) {
		return original && !DrawDistanceLimits.hides(entity);
	}
}
