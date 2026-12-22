package com.ephemera.mixin.client.engine;

import com.ephemera.render.instancing.InstancedModels;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(FeatureRenderDispatcher.class)
abstract class FeatureRenderDispatcherModelsMixin {
	@Shadow @Final private SubmitNodeStorage submitNodeStorage;

	@Inject(method = "renderSolidFeatures", at = @At("HEAD"))
	private void ephemera$drawModels(CallbackInfo ci) {
		InstancedModels.draw(this.submitNodeStorage.getSubmitsPerOrder().values());
	}
}
