package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiItemLayer;
import com.ephemera.render.item.LayerSharedQuadsAccess;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.special.SpecialModelRenderer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.List;

@Mixin(ItemStackRenderState.LayerRenderState.class)
abstract class LayerRenderStateAccessor implements GuiItemLayer {
	@Shadow private ItemStackRenderState.FoilType foilType;
	@Shadow private SpecialModelRenderer<Object> specialRenderer;
	@Shadow @Final private List<BakedQuad> quads;

	@Override public ItemStackRenderState.FoilType ephemera$foilType() { return foilType; }
	@Override public boolean ephemera$hasSpecialRenderer() { return specialRenderer != null; }
	@Override public List<BakedQuad> ephemera$guiQuads() {
		return this instanceof LayerSharedQuadsAccess shared ? shared.ephemera$renderQuads() : quads;
	}
}
