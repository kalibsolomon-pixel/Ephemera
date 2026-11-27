package com.ephemera.render.gui;

import java.util.List;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;

/** Exposes package-private {@code GuiRenderState$Node} links and layer lists for retained-frame inspection. */
public interface GuiRenderStateNodeAccess {
	Object ephemera$up();
	List<GuiElementRenderState> ephemera$elementStates();
	List<GuiElementRenderState> ephemera$glyphStates();
	List<GuiItemRenderState> ephemera$itemStates();
	List<GuiTextRenderState> ephemera$textStates();
	List<PictureInPictureRenderState> ephemera$picturesInPictureStates();
}
