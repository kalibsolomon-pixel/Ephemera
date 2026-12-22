package com.ephemera.render.gui;

import java.util.List;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;

/** Exposes package-private {@code GuiRenderState$Node} links, intersection tests, and layer lists. */
public interface GuiRenderStateNodeAccess {
	void ephemera$resetNode();
	void ephemera$bindLayerIndex(GuiLayerIndex index);
	Object ephemera$up();
	Object ephemera$parent();
	boolean ephemera$intersectsNode(int left, int top, int right, int bottom, GuiLayerIndex fallbackIndex);
	List<GuiElementRenderState> ephemera$elementStates();
	List<GuiElementRenderState> ephemera$glyphStates();
	List<GuiItemRenderState> ephemera$itemStates();
	List<GuiTextRenderState> ephemera$textStates();
	List<PictureInPictureRenderState> ephemera$picturesInPictureStates();
}
