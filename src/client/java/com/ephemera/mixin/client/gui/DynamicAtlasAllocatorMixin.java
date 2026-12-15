package com.ephemera.mixin.client.gui;

import com.ephemera.core.gui.ModelIdentityKey;
import com.ephemera.render.gui.GuiAtlasSlotState;
import com.ephemera.render.gui.GuiRetainedFrameInvalidator;
import com.ephemera.render.gui.GuiSlotLookup;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.gui.render.DynamicAtlasAllocator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lets {@code GuiItemAtlas} skip the key-map probe for an item whose slot it already knows. A slot is live
 * while its bit in {@code freeSlots} is clear, and it belongs to the key stamped on it when it was allocated;
 * a slot that was freed and handed to another key fails one of those two checks.
 */
@Mixin(DynamicAtlasAllocator.class)
abstract class DynamicAtlasAllocatorMixin implements GuiSlotLookup {
	@Shadow @Final private int width;
	@Shadow @Final private List<DynamicAtlasAllocator.Slot> slots;
	@Shadow @Final private Map<Object, DynamicAtlasAllocator.Slot> usedSlotByKey;
	@Shadow @Final private BitSet freeSlots;

	/**
	 * @author Ephemera
	 * @reason O(1) headroom fast path + allocation-free missing-key count replaces Guava
	 *         {@code Sets.union(...).size()} which allocated and iterated every item key on every frame.
	 */
	@Overwrite
	public boolean hasSpaceForAll(Set<Object> keys) {
		int capacity = this.slots.size();
		int used = this.usedSlotByKey.size();
		if (used + keys.size() <= capacity) {
			return true;
		}
		int free = capacity - used;
		int missing = 0;
		for (Object key : keys) {
			if (!this.usedSlotByKey.containsKey(key) && ++missing > free) {
				return false;
			}
		}
		return true;
	}

	@WrapOperation(
		method = "getOrAllocate",
		at = @At(value = "INVOKE", target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;")
	)
	private Object ephemera$stampOwner(Map<Object, Object> map, Object key, Object slot, Operation<Object> original) {
		if (slot instanceof GuiAtlasSlotState state) {
			state.ephemera$setOwner(key);
		}
		return original.call(map, key, slot);
	}

	@Override
	public DynamicAtlasAllocator.Slot ephemera$revalidate(DynamicAtlasAllocator.Slot slot, Object key, boolean discardAfterFrame) {
		if (!(slot instanceof GuiAtlasSlotState state) || freeSlots.get(slot.x() + slot.y() * width)) {
			return null;
		}
		Object owner = state.ephemera$owner();
		if (owner != key) {
			if (key instanceof ModelIdentityKey mik && mik.matchesCanonicalOwner(owner)) {
				state.ephemera$touch(discardAfterFrame);
				return slot;
			}
			if (owner == null || !owner.equals(key)) {
				return null;
			}
			if (key instanceof ModelIdentityKey mik && owner instanceof ModelIdentityKey ownerKey) {
				mik.rememberCanonicalOwner(ownerKey);
			}
		}
		state.ephemera$touch(discardAfterFrame);
		return slot;
	}

	@Inject(method = "reclaimSpaceFor", at = @At("RETURN"))
	private void ephemera$invalidateGuiRetainedOnReclaim(CallbackInfoReturnable<Boolean> cir) {
		GuiRetainedFrameInvalidator.bump();
	}
}
