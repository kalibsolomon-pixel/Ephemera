package com.ephemera.mixin.client.compat;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.renderer.RenderPipelines;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Iris 1.11.4 falls back to vanilla drawing for offset grayscale text in shadow passes.
 * With a no-error GL context this can leave the window drawing to COLOR_ATTACHMENT0
 * instead of BACK, freezing the displayed frame even as the main target keeps updating.
 * Reuse Iris's grayscale selectors. The offset remains part of the original render state.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.IrisPipelines", remap = false)
abstract class IrisTextPipelineMixin {
	@Shadow @Final private static java.util.Map<RenderPipeline, Object> coreShaderMap;
	@Shadow @Final private static java.util.Map<RenderPipeline, Object> coreShaderMapShadow;

	@Inject(method = "<clinit>", at = @At("TAIL"))
	private static void ephemera$registerOffsetText(CallbackInfo ci) {
		for (var programs : java.util.List.of(coreShaderMap, coreShaderMapShadow)) {
			var grayscale = programs.get(RenderPipelines.TEXT_GRAYSCALE);
			if (grayscale != null) {
				programs.putIfAbsent(RenderPipelines.TEXT_GRAYSCALE_POLYGON_OFFSET, grayscale);
			}
		}
	}
}
