package com.ephemera.mixin.client.model;

import com.ephemera.render.fastwrite.FastQuadWriter;
import com.ephemera.render.model.PlainBlockModel;
import com.ephemera.render.terrain.VisibleSpriteTracker;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.feature.BlockModelFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Writes all quads of a block display, minecart block or carried block in one go. */
@Mixin(BlockModelFeatureRenderer.class)
abstract class BlockModelFeatureRendererFastMixin {
	@Redirect(
		method = "buildGroup",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/feature/BlockModelFeatureRenderer$Submit;modelParts()Ljava/util/List;")
	)
	private List<BlockStateModelPart> ephemera$writeTogether(BlockModelFeatureRenderer.Submit submit, @Local(ordinal = 1) VertexConsumer buffer) {
		List<BlockStateModelPart> parts = submit.modelParts();
		if (submit.tintColor() == -1 && submit.sheetedDecalPose() == null && parts instanceof PlainBlockModel.Parts shown) {
			PlainBlockModel model = shown.model();
			if (model != null && FastQuadWriter.writeItemRun(buffer, submit.pose(), model.quads, 0, model.quads.size(),
					submit.tintLayers(), submit.lightCoords(), submit.overlayCoords(), VisibleSpriteTracker.trackingOnRenderThread())) {
				return List.of();
			}
		}
		return parts;
	}
}
