package com.ephemera.render.gui;

import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import org.jspecify.annotations.Nullable;

/**
 * Duck interface mixed into {@code TrackingItemStackRenderState} to reuse its immutable
 * {@link GuiItemRenderState} wrapper across frames when the cached item state renders at the
 * same pose, slot coordinates, and scissor area.
 */
public interface GuiItemStateReuseAccess {
	@Nullable GuiItemRenderState ephemera$cachedGuiItemState();

	void ephemera$setCachedGuiItemState(@Nullable GuiItemRenderState state);
}
