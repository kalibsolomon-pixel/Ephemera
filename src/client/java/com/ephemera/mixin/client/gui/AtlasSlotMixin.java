package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiAtlasSlotState;
import net.minecraft.client.gui.render.DynamicAtlasAllocator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

@Mixin(DynamicAtlasAllocator.Slot.class)
abstract class AtlasSlotMixin implements GuiAtlasSlotState {
	@Shadow private DynamicAtlasAllocator.SlotState externalState;
	@Shadow private boolean discardAfterFrame;

	@Unique private long ephemera$contentVersion;
	@Unique private boolean ephemera$staticFoil;
	@Unique private Object ephemera$owner;

	@Override
	public long ephemera$contentVersion() {
		return ephemera$contentVersion;
	}

	@Override
	public void ephemera$setContentVersion(long version) {
		ephemera$contentVersion = version;
	}

	@Override
	public boolean ephemera$staticFoil() {
		return ephemera$staticFoil;
	}

	@Override
	public void ephemera$setStaticFoil(boolean value) {
		ephemera$staticFoil = value;
	}

	@Override
	public void ephemera$markStale() {
		externalState = DynamicAtlasAllocator.SlotState.STALE;
	}

	@Override
	public Object ephemera$owner() {
		return ephemera$owner;
	}

	@Override
	public void ephemera$setOwner(Object key) {
		ephemera$owner = key;
		ephemera$staticFoil = false;
	}

	@Override
	public void ephemera$touch(boolean discardAfterFrame) {
		this.discardAfterFrame |= discardAfterFrame;
		externalState = DynamicAtlasAllocator.SlotState.READY;
	}
}
