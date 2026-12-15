package com.ephemera.mixin.common;

import java.util.Collections;
import java.util.Iterator;
import java.util.Set;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Skips allocating an {@code ObjectOpenHashSet$SetIterator} and clearing an already-empty set on
 * every living-entity tick in {@link LivingEntity#refreshDirtyAttributes()} (~1.05 MB / 6 s on
 * both render and server threads).
 */
@Mixin(LivingEntity.class)
abstract class LivingEntityDirtyAttributesMixin {
	@Redirect(
		method = "refreshDirtyAttributes",
		at = @At(value = "INVOKE", target = "Ljava/util/Set;iterator()Ljava/util/Iterator;")
	)
	private Iterator<AttributeInstance> ephemera$skipEmptyDirtyIterator(Set<AttributeInstance> dirty) {
		return dirty.isEmpty() ? Collections.emptyIterator() : dirty.iterator();
	}

	@Redirect(
		method = "refreshDirtyAttributes",
		at = @At(value = "INVOKE", target = "Ljava/util/Set;clear()V")
	)
	private void ephemera$skipEmptyDirtyClear(Set<AttributeInstance> dirty) {
		if (!dirty.isEmpty()) {
			dirty.clear();
		}
	}
}
