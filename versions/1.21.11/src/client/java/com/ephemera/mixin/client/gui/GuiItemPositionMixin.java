package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.PacedItem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(targets = "net.minecraft.client.gui.render.GuiRenderer$AtlasPosition")
abstract class GuiItemPositionMixin implements PacedItem {
	@Unique private long ephemera$drawn;

	@Override
	public long ephemera$drawn() {
		return this.ephemera$drawn;
	}

	@Override
	public void ephemera$drawn(long time) {
		this.ephemera$drawn = time;
	}
}
