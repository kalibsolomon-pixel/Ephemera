package com.ephemera.engine.common;

import net.minecraft.network.chat.Component;
import net.minecraft.network.syncher.EntityDataAccessor;
import org.jspecify.annotations.Nullable;

/**
 * Duck access mixed into {@code Entity} for O(1) plain-field reads of {@code DATA_CUSTOM_NAME}
 * presence, reference, and {@code DATA_CUSTOM_NAME_VISIBLE}, maintained synchronously from
 * {@code SynchedEntityData} mutations across all entity subclasses.
 */
public interface EntityCustomNameCacheAccess {
	final class Accessors {
		public static volatile EntityDataAccessor<?> customName;
		public static volatile EntityDataAccessor<?> customNameVisible;
		/** Set true only once SynchedEntityDataCustomNameMixin has actually instrumented SynchedEntityData. */
		public static volatile boolean updaterActive;

		private Accessors() {}
	}

	void ephemera$setHasCustomName(boolean present);

	void ephemera$setCustomName(@Nullable Component name);

	@Nullable Component ephemera$cachedCustomName();

	boolean ephemera$isCustomNameCacheActive();

	void ephemera$setCustomNameVisible(boolean visible);
}
