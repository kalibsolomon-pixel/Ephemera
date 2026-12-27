package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.NameTagDisplayCache;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Stores a lazily allocated per-entity nametag cache entry directly on {@link Entity}. */
@Mixin(Entity.class)
abstract class EntityNameTagCacheMixin implements NameTagDisplayCache.EntityAccess {
	@Unique private NameTagDisplayCache.@Nullable Entry ephemera$nameTagEntry;

	@Override
	public NameTagDisplayCache.@Nullable Entry ephemera$nameTagEntry() {
		return this.ephemera$nameTagEntry;
	}

	@Override
	public void ephemera$setNameTagEntry(NameTagDisplayCache.@Nullable Entry entry) {
		this.ephemera$nameTagEntry = entry;
	}
}
