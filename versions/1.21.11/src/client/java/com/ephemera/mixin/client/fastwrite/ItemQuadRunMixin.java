package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.VertexRun;
import com.ephemera.render.fastwrite.VertexRuns;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.entity.ItemRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Writes all quads of an item at once. */
@Mixin(ItemRenderer.class)
abstract class ItemQuadRunMixin {
	@Inject(method = "renderQuadList", at = @At("HEAD"), cancellable = true)
	private static void ephemera$writeQuads(PoseStack poses, VertexConsumer out, List<BakedQuad> quads, int[] tints, int light, int overlay,
			CallbackInfo ci) {
		VertexConsumer glint = null;
		if (out instanceof VertexRun.Pair pair) {
			glint = pair.ephemera$first();
			out = pair.ephemera$second();
		}
		if (VertexRuns.items(out, glint, poses.last(), quads, 0, quads.size(), tints, light, overlay)) ci.cancel();
	}
}
