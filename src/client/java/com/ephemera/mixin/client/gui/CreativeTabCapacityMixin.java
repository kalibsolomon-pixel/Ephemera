package com.ephemera.mixin.client.gui;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenCustomHashSet;
import java.util.Set;
import net.minecraft.world.item.CreativeModeTab;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = "net.minecraft.world.item.CreativeModeTab$ItemDisplayBuilder")
abstract class CreativeTabCapacityMixin {
	@ModifyExpressionValue(method = "<init>", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/item/ItemStackLinkedSet;createTypeAndComponentsSet()Ljava/util/Set;"))
	Set<?> ephemera$reserveTabItems(Set<?> items, @Local(argsOnly = true) CreativeModeTab tab) {
		// Both display sets start small. Growing them during the first inventory open
		// repeatedly hashes every previously inserted stack's full component map.
		// Reserve only on empty fastutil sets, preserving vanilla's strategy and order.
		if (items instanceof ObjectLinkedOpenCustomHashSet<?> set && set.isEmpty()) {
			if (tab.getType() == CreativeModeTab.Type.SEARCH) {
				set.ensureCapacity(2048);
			} else if (tab.getType() == CreativeModeTab.Type.CATEGORY) {
				set.ensureCapacity(192);
			}
		}
		return items;
	}
}
