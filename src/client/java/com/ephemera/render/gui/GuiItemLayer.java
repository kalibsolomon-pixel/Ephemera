package com.ephemera.render.gui;

import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import java.util.List;

/** Read-only view of the active layer. Special renderers need the conservative tick refresh. */
public interface GuiItemLayer {
	ItemStackRenderState.FoilType ephemera$foilType();
	boolean ephemera$hasSpecialRenderer();
	List<BakedQuad> ephemera$guiQuads();
}
