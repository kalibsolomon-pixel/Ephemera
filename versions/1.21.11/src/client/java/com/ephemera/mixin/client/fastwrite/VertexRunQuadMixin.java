package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.VertexRuns;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.util.ARGB;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(BufferBuilder.class)
abstract class VertexRunQuadMixin implements VertexConsumer {
	@Override
	public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float red, float green, float blue, float alpha, int light, int overlay) {
		int color = ARGB.colorFromFloat(alpha, red, green, blue);
		light = LightTexture.lightCoordsWithEmission(light, quad.lightEmission());
		if (!VertexRuns.quad(this, pose, quad.position0(), quad.position1(), quad.position2(), quad.position3(),
				quad.packedUV0(), quad.packedUV1(), quad.packedUV2(), quad.packedUV3(), quad.direction(), overlay,
				color, color, color, color, light, light, light, light)) {
			VertexConsumer.super.putBulkData(pose, quad, red, green, blue, alpha, light, overlay);
		}
	}

	@Override
	public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] shade, float red, float green, float blue, float alpha, int[] light, int overlay) {
		int glow = quad.lightEmission();
		if (!VertexRuns.quad(this, pose, quad.position0(), quad.position1(), quad.position2(), quad.position3(),
				quad.packedUV0(), quad.packedUV1(), quad.packedUV2(), quad.packedUV3(), quad.direction(), overlay,
				ARGB.colorFromFloat(alpha, shade[0] * red, shade[0] * green, shade[0] * blue),
				ARGB.colorFromFloat(alpha, shade[1] * red, shade[1] * green, shade[1] * blue),
				ARGB.colorFromFloat(alpha, shade[2] * red, shade[2] * green, shade[2] * blue),
				ARGB.colorFromFloat(alpha, shade[3] * red, shade[3] * green, shade[3] * blue),
				LightTexture.lightCoordsWithEmission(light[0], glow), LightTexture.lightCoordsWithEmission(light[1], glow),
				LightTexture.lightCoordsWithEmission(light[2], glow), LightTexture.lightCoordsWithEmission(light[3], glow))) {
			VertexConsumer.super.putBulkData(pose, quad, shade, red, green, blue, alpha, light, overlay);
		}
	}
}
