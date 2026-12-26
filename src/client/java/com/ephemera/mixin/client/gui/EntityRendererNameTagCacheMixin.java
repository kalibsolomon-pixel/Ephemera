package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.NameTagDisplayCache;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Caches the display-name {@link Component} returned by {@link EntityRenderer#getNameTag} per
 * entity (validated every frame against live team, prefix/suffix, color, profile/custom-name,
 * language, and font generation), eliminating per-frame {@code PlayerTeam.formatNameForTeam} +
 * {@code Style} + {@code HoverEvent} allocation churn while keeping {@code Entity.getDisplayName}
 * globally untouched.
 */
@Mixin(EntityRenderer.class)
abstract class EntityRendererNameTagCacheMixin {
	@WrapOperation(
		method = "getNameTag",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/entity/Entity;getDisplayName()Lnet/minecraft/network/chat/Component;"
		)
	)
	private Component ephemera$cacheNameTagDisplayName(Entity entity, Operation<Component> original) {
		EntityRenderer<?, ?> self = (EntityRenderer<?, ?>) (Object) this;
		Component cached = NameTagDisplayCache.lookupNameTag(self, entity);
		if (cached != null) {
			return cached;
		}
		Component built = original.call(entity);
		NameTagDisplayCache.storeNameTag(self, entity, built);
		return built;
	}
}
