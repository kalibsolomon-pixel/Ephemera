package com.ephemera.mixin.common;

import com.ephemera.engine.common.EntityCustomNameCacheAccess;
import java.util.Optional;
import net.minecraft.network.chat.Component;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces repeated {@code SynchedEntityData.get(DATA_CUSTOM_NAME_VISIBLE)} and
 * {@code SynchedEntityData.get(DATA_CUSTOM_NAME)} lookups inside hot per-entity name-tag checks
 * with direct boolean field reads maintained on every {@code SynchedEntityData} write/sync.
 */
@Mixin(Entity.class)
abstract class EntityCustomNameCacheMixin implements EntityCustomNameCacheAccess {
	@Shadow @Final private static EntityDataAccessor<Optional<Component>> DATA_CUSTOM_NAME;
	@Shadow @Final private static EntityDataAccessor<Boolean> DATA_CUSTOM_NAME_VISIBLE;

	@Unique private boolean ephemera$hasCustomName;
	@Unique private boolean ephemera$customNameVisible;

	@Inject(method = "<clinit>", at = @At("TAIL"))
	private static void ephemera$publishCustomNameAccessors(CallbackInfo ci) {
		Accessors.customName = DATA_CUSTOM_NAME;
		Accessors.customNameVisible = DATA_CUSTOM_NAME_VISIBLE;
	}

	@Override
	public void ephemera$setHasCustomName(boolean present) {
		this.ephemera$hasCustomName = present;
	}

	@Override
	public void ephemera$setCustomNameVisible(boolean visible) {
		this.ephemera$customNameVisible = visible;
	}

	/**
	 * @author Ephemera
	 * @reason Direct boolean field read kept in sync by {@link SynchedEntityDataCustomNameMixin}.
	 */
	@Overwrite
	public boolean hasCustomName() {
		return this.ephemera$hasCustomName;
	}

	/**
	 * @author Ephemera
	 * @reason Direct boolean field read kept in sync by {@link SynchedEntityDataCustomNameMixin}.
	 */
	@Overwrite
	public boolean isCustomNameVisible() {
		return this.ephemera$customNameVisible;
	}
}
