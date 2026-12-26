package com.ephemera.mixin.client.backend;

import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanGpuBuffer;
import com.mojang.blaze3d.vulkan.VulkanRenderPipeline;
import java.util.Map;
import java.util.function.Supplier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Eliminates both the capturing {@code computeIfAbsent} lambda and {@code @WrapMethod}
 * {@code Operation} closure allocations on every hot-path {@code VulkanDevice.getOrCompilePipeline}
 * cache hit (~33 MiB/20s on live PvP servers).
 */
@Mixin(VulkanDevice.class)
abstract class VulkanDevicePipelineCacheFastMixin {
	@Shadow @Final private Map<RenderPipeline, VulkanRenderPipeline> pipelineCache;
	@Shadow @Final private ShaderSource defaultShaderSource;

	@Shadow
	private VulkanRenderPipeline compilePipeline(RenderPipeline pipeline, ShaderSource source) {
		throw new AssertionError();
	}

	@Unique private long ephemera$bufCreateStartNs;

	@Inject(
		method = "createBuffer(Ljava/util/function/Supplier;IJ)Lcom/mojang/blaze3d/vulkan/VulkanGpuBuffer;",
		at = @At("HEAD")
	)
	private void ephemera$beginCreateBuffer(Supplier<String> label, int usage, long size,
											CallbackInfoReturnable<VulkanGpuBuffer> cir) {
		if (RenderSystem.isOnRenderThread()) {
			ephemera$bufCreateStartNs = FrameStallDiagnostics.isEnabled() ? System.nanoTime() : 0L;
		}
	}

	@Inject(
		method = "createBuffer(Ljava/util/function/Supplier;IJ)Lcom/mojang/blaze3d/vulkan/VulkanGpuBuffer;",
		at = @At("RETURN")
	)
	private void ephemera$endCreateBuffer(Supplier<String> label, int usage, long size,
										  CallbackInfoReturnable<VulkanGpuBuffer> cir) {
		if (!RenderSystem.isOnRenderThread()) {
			return;
		}
		long start = ephemera$bufCreateStartNs;
		ephemera$bufCreateStartNs = 0L;
		if (start != 0L) {
			long elapsed = System.nanoTime() - start;
			String bufLabel = null;
			if (elapsed >= 500_000L && label != null) {
				try {
					bufLabel = label.get();
				} catch (Throwable ignored) {
				}
			}
			FrameStallDiagnostics.addBufferCreateNs(elapsed, bufLabel);
		}
	}

	/**
	 * @author Ephemera
	 * @reason Truly zero-allocation pipeline cache lookup on hit, exact {@code computeIfAbsent}
	 *         compile+insert semantics on miss.
	 */
	@Overwrite
	protected VulkanRenderPipeline getOrCompilePipeline(RenderPipeline pipeline) {
		VulkanRenderPipeline cached = this.pipelineCache.get(pipeline);
		if (cached != null) {
			return cached;
		}
		boolean timePipe = FrameStallDiagnostics.isEnabled() && RenderSystem.isOnRenderThread();
		long t0 = timePipe ? System.nanoTime() : 0L;
		VulkanRenderPipeline compiled;
		try {
			compiled = this.compilePipeline(pipeline, this.defaultShaderSource);
		} finally {
			if (timePipe) {
				long elapsed = System.nanoTime() - t0;
				String pipeName = null;
				if (elapsed >= 500_000L && pipeline != null && pipeline.getLocation() != null) {
					pipeName = pipeline.getLocation().toString();
				}
				FrameStallDiagnostics.addPipelineCompileNs(elapsed, pipeName);
			}
		}
		if (compiled != null) {
			this.pipelineCache.put(pipeline, compiled);
		}
		return compiled;
	}
}
