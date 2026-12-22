package com.ephemera.mixin.client.model;

import com.ephemera.render.model.SinglePartModel;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.util.Unit;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;

/** Minecraft builds a new model around a single part each time one is drawn, seven per decorated pot. */
@Mixin({SubmitNodeStorage.class, SubmitNodeCollection.class})
abstract class SubmitModelPartMixin implements SubmitNodeCollector {
	@Override
	public void submitModelPart(ModelPart part, PoseStack pose, RenderType type, int light, int overlay,
			@Nullable TextureAtlasSprite sprite, int color, ModelFeatureRenderer.@Nullable CrumblingOverlay crumbling, int outlineColor) {
		this.submitModel(SinglePartModel.of(part, type), Unit.INSTANCE, pose, type, light, overlay, color, sprite, outlineColor, crumbling);
	}
}
