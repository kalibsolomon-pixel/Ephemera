package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.VertexRuns;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(BufferBuilder.class)
abstract class VertexRunQuadMixin implements VertexConsumer {
	@Override
	public void putBakedQuad(PoseStack.Pose pose, BakedQuad quad, QuadInstance instance) {
		int glow = quad.materialInfo().lightEmission();
		if (!VertexRuns.quad(this, pose, quad.position0(), quad.position1(), quad.position2(), quad.position3(),
				quad.packedUV0(), quad.packedUV1(), quad.packedUV2(), quad.packedUV3(), quad.direction(), instance.overlayCoords(),
				instance.getColor(0), instance.getColor(1), instance.getColor(2), instance.getColor(3),
				instance.getLightCoordsWithEmission(0, glow), instance.getLightCoordsWithEmission(1, glow),
				instance.getLightCoordsWithEmission(2, glow), instance.getLightCoordsWithEmission(3, glow))) {
			VertexConsumer.super.putBakedQuad(pose, quad, instance);
		}
	}
}
