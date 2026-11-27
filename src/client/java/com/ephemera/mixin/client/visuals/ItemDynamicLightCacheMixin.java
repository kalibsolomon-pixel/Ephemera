package com.ephemera.mixin.client.visuals;

import com.ephemera.visuals.ItemDynamicLightAccess;
import net.minecraft.world.item.Item;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(Item.class)
abstract class ItemDynamicLightCacheMixin implements ItemDynamicLightAccess {
	@Unique private int ephemera$dynamicLight = -1;

	@Override
	public int ephemera$getDynamicLight() {
		return ephemera$dynamicLight;
	}

	@Override
	public void ephemera$setDynamicLight(int level) {
		ephemera$dynamicLight = level;
	}
}
