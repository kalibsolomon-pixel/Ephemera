package com.ephemera.mixin.client.backend;

import com.ephemera.visuals.VisualsDiagnostics;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Time synchronous backend compilation only. Background jobs do not block this frame here. */
@Mixin(value = VulkanDevice.class, targets = "com.mojang.blaze3d.opengl.GlDevice")
abstract class PipelineTimingMixin {
	@Unique private long ephemera$compileStart;

	@Inject(method = "compilePipeline", at = @At("HEAD"))
	private void ephemera$beginCompile(CallbackInfoReturnable<?> cir) {
		if (RenderSystem.isOnRenderThread()) {
			ephemera$compileStart = VisualsDiagnostics.recording() ? System.nanoTime() : 0L;
		}
	}

	@Inject(method = "compilePipeline", at = @At("RETURN"))
	private void ephemera$endCompile(CallbackInfoReturnable<?> cir) {
		if (RenderSystem.isOnRenderThread() && ephemera$compileStart != 0L) {
			VisualsDiagnostics.pipelineCompiled(System.nanoTime() - ephemera$compileStart);
			ephemera$compileStart = 0L;
		}
	}
}
