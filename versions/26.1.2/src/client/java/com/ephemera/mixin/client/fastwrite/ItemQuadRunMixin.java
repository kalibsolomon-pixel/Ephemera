package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.VertexRuns;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Writes all quads of an item that share a texture at once. */
@Mixin(ItemFeatureRenderer.class)
abstract class ItemQuadRunMixin {
	@WrapOperation(method = "renderItem", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/SubmitNodeStorage$ItemSubmit;quads()Ljava/util/List;"))
	private List<BakedQuad> ephemera$writeQuads(SubmitNodeStorage.ItemSubmit submit, Operation<List<BakedQuad>> original,
			@Local(argsOnly = true) MultiBufferSource.BufferSource buffers) {
		List<BakedQuad> quads = original.call(submit);
		boolean glinting = submit.foilType() == ItemStackRenderState.FoilType.STANDARD;
		if (quads.isEmpty() || submit.outlineColor() != 0 || !glinting && submit.foilType() != ItemStackRenderState.FoilType.NONE) return quads;
		int from = 0;
		while (from < quads.size()) {
			RenderType type = quads.get(from).materialInfo().itemRenderType();
			int to = from + 1;
			while (to < quads.size() && quads.get(to).materialInfo().itemRenderType() == type) to++;
			VertexConsumer glint = glinting ? buffers.getBuffer(ItemFeatureRenderer.getFoilRenderType(type, true)) : null;
			if (!VertexRuns.items(buffers.getBuffer(type), glint, submit.pose(), quads, from, to, submit.tintLayers(),
					submit.lightCoords(), submit.overlayCoords())) {
				// The game's own loop does the rest.
				return quads.subList(from, quads.size());
			}
			from = to;
		}
		return List.of();
	}
}
