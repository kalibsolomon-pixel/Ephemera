package com.ephemera.mixin.client.engine;

import com.ephemera.render.instancing.StillModels;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
abstract class LevelRendererStillMixin {
	@Inject(method = "submitBlockEntities", at = @At("RETURN"))
	private void ephemera$submitStill(PoseStack pose, LevelRenderState state, SubmitNodeCollector collector, CallbackInfo ci) {
		StillModels.frame(state).submit(collector, pose);
	}
}
