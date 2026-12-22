package com.ephemera.mixin.client.engine;

import com.ephemera.render.instancing.ModelInstancing;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Scan world and hand dispatches independently, after sorting and before the first buildGroup. */
@Mixin(FeatureRenderDispatcher.class)
abstract class FeatureRenderDispatcherInstancingMixin {
	@Shadow @Final private FeatureRenderDispatcher.PreparedFrame preparedFrame;

	@Inject(method = "prepareFrameWithContext", require = 0, at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/SubmitNodeStorage;drainPhases(Ljava/util/function/Consumer;)V",
		shift = At.Shift.AFTER))
	private void ephemera$scanDispatch(CallbackInfoReturnable<FeatureRenderDispatcher.PreparedFrame> cir) {
		if (preparedFrame instanceof PreparedFrameAccessor frame) {
			ModelInstancing.scanDispatch(frame.ephemera$allSubmits());
		}
	}
}
