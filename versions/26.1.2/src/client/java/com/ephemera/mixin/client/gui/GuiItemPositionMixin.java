package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.PacedItem;
import net.minecraft.client.gui.render.DynamicAtlasAllocator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

@Mixin(DynamicAtlasAllocator.Slot.class)
abstract class GuiItemPositionMixin implements PacedItem {
	@Shadow private DynamicAtlasAllocator.SlotState externalState;
	@Unique private long ephemera$drawn;

	@Override
	public long ephemera$drawn() {
		return this.ephemera$drawn;
	}

	@Override
	public void ephemera$drawn(long time) {
		this.ephemera$drawn = time;
	}

	@Override
	public void ephemera$redraw() {
		this.externalState = DynamicAtlasAllocator.SlotState.STALE;
	}
}
