package com.ephemera.mixin.client.backend;

import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The Vulkan pipeline and buffer counters have separate hooks. Only time real GL work on misses. */
@Mixin(targets = "com.mojang.blaze3d.opengl.GlDevice")
abstract class GlDeviceTimingMixin {
	@Unique private long ephemera$glPipelineStart;
	@Unique private long ephemera$glBufferStart;

	@Inject(method = "compilePipeline", at = @At("HEAD"))
	private void ephemera$startGlPipeline(CallbackInfoReturnable<?> cir) {
		if (FrameStallDiagnostics.isEnabled() && RenderSystem.isOnRenderThread()) {
			ephemera$glPipelineStart = System.nanoTime();
		}
	}

	@Inject(method = "compilePipeline", at = @At("RETURN"))
	private void ephemera$endGlPipeline(RenderPipeline pipeline, ShaderSource source, CallbackInfoReturnable<?> cir) {
		if (ephemera$glPipelineStart != 0L && RenderSystem.isOnRenderThread()) {
			long elapsed = System.nanoTime() - ephemera$glPipelineStart;
			ephemera$glPipelineStart = 0L;
			FrameStallDiagnostics.addPipelineCompileNs(elapsed, elapsed >= 500_000L ? pipeline.getLocation().toString() : null);
		}
	}

	@Inject(method = {
		"createBuffer(Ljava/util/function/Supplier;IJ)Lcom/mojang/blaze3d/buffers/GpuBuffer;",
		"createBuffer(Ljava/util/function/Supplier;ILjava/nio/ByteBuffer;)Lcom/mojang/blaze3d/buffers/GpuBuffer;"
	}, at = @At("HEAD"))
	private void ephemera$startGlBuffer(CallbackInfoReturnable<?> cir) {
		if (FrameStallDiagnostics.isEnabled() && RenderSystem.isOnRenderThread()) {
			ephemera$glBufferStart = System.nanoTime();
		}
	}

	@Inject(method = {
		"createBuffer(Ljava/util/function/Supplier;IJ)Lcom/mojang/blaze3d/buffers/GpuBuffer;",
		"createBuffer(Ljava/util/function/Supplier;ILjava/nio/ByteBuffer;)Lcom/mojang/blaze3d/buffers/GpuBuffer;"
	}, at = @At("RETURN"))
	private void ephemera$endGlBuffer(CallbackInfoReturnable<?> cir) {
		if (ephemera$glBufferStart != 0L && RenderSystem.isOnRenderThread()) {
			FrameStallDiagnostics.addBufferCreateNs(System.nanoTime() - ephemera$glBufferStart);
			ephemera$glBufferStart = 0L;
		}
	}
}
