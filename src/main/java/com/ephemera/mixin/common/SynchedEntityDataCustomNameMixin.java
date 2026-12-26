package com.ephemera.mixin.common;

import com.ephemera.engine.common.EntityCustomNameCacheAccess;
import java.util.Optional;
import net.minecraft.network.chat.Component;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SyncedDataHolder;
import net.minecraft.network.syncher.SynchedEntityData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Mirrors {@code Entity.DATA_CUSTOM_NAME} and {@code Entity.DATA_CUSTOM_NAME_VISIBLE} initial
 * values, local {@code set} writes, and client-synced {@code assignValue} updates onto
 * {@link EntityCustomNameCacheAccess} regardless of entity subclass {@code onSyncedDataUpdated}
 * overrides.
 */
@Mixin(SynchedEntityData.class)
abstract class SynchedEntityDataCustomNameMixin {
	@Shadow @Final private SyncedDataHolder entity;
	@Shadow @Final private SynchedEntityData.DataItem<?>[] itemsById;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void ephemera$initCustomNameCache(CallbackInfo ci) {
		if (!EntityCustomNameCacheAccess.Accessors.updaterActive) {
			EntityCustomNameCacheAccess.Accessors.updaterActive = true;
		}
		if (!(this.entity instanceof EntityCustomNameCacheAccess cache)) {
			return;
		}
		SynchedEntityData.DataItem<?>[] items = this.itemsById;
		EntityDataAccessor<?> visAcc = EntityCustomNameCacheAccess.Accessors.customNameVisible;
		if (visAcc != null) {
			int id = visAcc.id();
			if (id >= 0 && id < items.length) {
				SynchedEntityData.DataItem<?> item = items[id];
				if (item != null && item.getAccessor() != null && item.getAccessor().id() == id && item.getValue() instanceof Boolean b) {
					cache.ephemera$setCustomNameVisible(b);
				}
			}
		}
		EntityDataAccessor<?> nameAcc = EntityCustomNameCacheAccess.Accessors.customName;
		if (nameAcc != null) {
			int id = nameAcc.id();
			if (id >= 0 && id < items.length) {
				SynchedEntityData.DataItem<?> item = items[id];
				if (item != null && item.getAccessor() != null && item.getAccessor().id() == id && item.getValue() instanceof Optional<?> opt) {
					Component name = opt.isPresent() && opt.get() instanceof Component comp ? comp : null;
					cache.ephemera$setHasCustomName(opt.isPresent());
					cache.ephemera$setCustomName(name);
				}
			}
		}
	}

	@Inject(
		method = "set(Lnet/minecraft/network/syncher/EntityDataAccessor;Ljava/lang/Object;Z)V",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/network/syncher/SynchedEntityData$DataItem;setValue(Ljava/lang/Object;)V",
			shift = At.Shift.AFTER
		)
	)
	private <T> void ephemera$mirrorSet(EntityDataAccessor<T> accessor, T value, boolean force, CallbackInfo ci) {
		ephemera$mirror(accessor, value);
	}

	@Inject(method = "assignValue", at = @At("TAIL"))
	private <T> void ephemera$mirrorAssignValue(SynchedEntityData.DataItem<T> item, SynchedEntityData.DataValue<?> dataValue, CallbackInfo ci) {
		ephemera$mirror(item.getAccessor(), dataValue.value());
	}

	@Unique
	private void ephemera$mirror(EntityDataAccessor<?> accessor, Object value) {
		if (accessor == null || !(this.entity instanceof EntityCustomNameCacheAccess cache)) {
			return;
		}
		int id = accessor.id();
		EntityDataAccessor<?> visAcc = EntityCustomNameCacheAccess.Accessors.customNameVisible;
		if (visAcc != null && id == visAcc.id()) {
			cache.ephemera$setCustomNameVisible(Boolean.TRUE.equals(value));
			return;
		}
		EntityDataAccessor<?> nameAcc = EntityCustomNameCacheAccess.Accessors.customName;
		if (nameAcc != null && id == nameAcc.id()) {
			boolean present = value instanceof Optional<?> opt && opt.isPresent();
			Component name = present && ((Optional<?>) value).get() instanceof Component comp ? comp : null;
			cache.ephemera$setHasCustomName(present);
			cache.ephemera$setCustomName(name);
		}
	}
}
