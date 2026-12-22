package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.VertexRuns;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ModelPart.Cube.class)
abstract class ModelPartCubeFastWriteMixin {
	@Shadow @Final public ModelPart.Polygon[] polygons;

	@Inject(method = "compile", at = @At("HEAD"), cancellable = true)
	private void ephemera$writeCube(PoseStack.Pose pose, VertexConsumer out, int light, int overlay, int color, CallbackInfo ci) {
		if (VertexRuns.cube(out, pose, this.polygons, light, overlay, color)) ci.cancel();
	}
}
