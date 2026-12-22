package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.VertexRun;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.block.model.BakedQuad;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "com.mojang.blaze3d.vertex.VertexMultiConsumer$Double")
abstract class VertexRunPairMixin implements VertexConsumer, VertexRun.Pair {
	@Shadow @Final private VertexConsumer first;
	@Shadow @Final private VertexConsumer second;

	@Override
	public VertexConsumer ephemera$first() {
		return this.first;
	}

	@Override
	public VertexConsumer ephemera$second() {
		return this.second;
	}

	@Override
	public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float red, float green, float blue, float alpha, int light, int overlay) {
		this.first.putBulkData(pose, quad, red, green, blue, alpha, light, overlay);
		this.second.putBulkData(pose, quad, red, green, blue, alpha, light, overlay);
	}
}
