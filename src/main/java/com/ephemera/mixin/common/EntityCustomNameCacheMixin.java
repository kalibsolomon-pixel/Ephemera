package com.ephemera.mixin.common;

import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.engine.common.EntityCustomNameCacheAccess;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.Optional;
import net.minecraft.network.chat.Component;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces repeated {@code SynchedEntityData.get(DATA_CUSTOM_NAME_VISIBLE)} and
 * {@code SynchedEntityData.get(DATA_CUSTOM_NAME)} lookups inside hot per-entity name-tag checks
 * with direct boolean field reads maintained on every {@code SynchedEntityData} write/sync.
 *
 * <p>Uses {@code @WrapMethod} gated on {@link EntityCustomNameCacheAccess.Accessors#updaterActive}
 * so if {@code SynchedEntityDataCustomNameMixin} did not apply, vanilla getters remain active.
 */
@Mixin(Entity.class)
abstract class EntityCustomNameCacheMixin implements EntityCustomNameCacheAccess {
	@Shadow @Final private static EntityDataAccessor<Optional<Component>> DATA_CUSTOM_NAME;
	@Shadow @Final private static EntityDataAccessor<Boolean> DATA_CUSTOM_NAME_VISIBLE;

	@Unique private static volatile boolean ephemera$updaterConfirmed;
	@Unique private boolean ephemera$hasCustomName;
	@Unique private Component ephemera$customName;
	@Unique private boolean ephemera$customNameVisible;

	@Unique
	private static boolean ephemera$canUseCache() {
		if (ephemera$updaterConfirmed) {
			return true;
		}
		if (Accessors.updaterActive && MixinHealth.isConfirmedApplied("SynchedEntityDataCustomNameMixin")) {
			ephemera$updaterConfirmed = true;
			return true;
		}
		return false;
	}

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
	public void ephemera$setCustomName(Component name) {
		this.ephemera$customName = name;
	}

	@Override
	public Component ephemera$cachedCustomName() {
		return this.ephemera$customName;
	}

	@Override
	public boolean ephemera$isCustomNameCacheActive() {
		return ephemera$canUseCache();
	}

	@Override
	public void ephemera$setCustomNameVisible(boolean visible) {
		this.ephemera$customNameVisible = visible;
	}

	@WrapMethod(method = "hasCustomName")
	private boolean ephemera$fastHasCustomName(Operation<Boolean> original) {
		return ephemera$canUseCache() ? this.ephemera$hasCustomName : original.call();
	}

	@WrapMethod(method = "isCustomNameVisible")
	private boolean ephemera$fastIsCustomNameVisible(Operation<Boolean> original) {
		return ephemera$canUseCache() ? this.ephemera$customNameVisible : original.call();
	}
}
