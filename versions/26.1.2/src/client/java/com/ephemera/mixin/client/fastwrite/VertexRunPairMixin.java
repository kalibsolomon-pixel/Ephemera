package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.VertexRun;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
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
	public void putBakedQuad(PoseStack.Pose pose, BakedQuad quad, QuadInstance instance) {
		this.first.putBakedQuad(pose, quad, instance);
		this.second.putBakedQuad(pose, quad, instance);
	}
}
