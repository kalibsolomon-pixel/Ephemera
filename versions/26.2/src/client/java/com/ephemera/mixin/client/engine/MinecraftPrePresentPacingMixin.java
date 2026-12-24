package com.ephemera.mixin.client.engine;

import com.ephemera.mixin.client.backend.CommandEncoderBackendAccessor;
import com.ephemera.render.backend.GlDxgiAsyncPresenter;
import com.ephemera.render.backend.GlEncoderBridge;
import com.ephemera.render.backend.VulkanDxgiAsyncPresenter;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuSurface;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Stage 2 pre-present cadence alignment hook inside {@code Minecraft.renderFrame}, invoked
 * immediately AFTER {@code CommandEncoder.submit()} and BEFORE {@code GpuSurface.present()} so
 * GPU command execution overlaps the residual wait and present intervals stay flat across both
 * 20 Hz game-tick frames and non-tick frames.
 *
 * <p>On uncapped OpenGL frames, also brackets the final {@code submit()} + {@code present()} using
 * the actual submitted encoder (zero extra frontend allocations on Vulkan or OpenGL) so
 * {@code GlCommandEncoder} runs {@code glfwSwapBuffers} before waiting on the oldest in-flight
 * fence and rotating transient memory, guaranteed to drain on skipped or exceptional exits too.
 */
@Mixin(value = Minecraft.class, priority = 10500)
abstract class MinecraftPrePresentPacingMixin {
	@Shadow @Final private GpuSurface windowSurface;
	@Unique private static final boolean EPHEMERA$DIAG_GL = Boolean.getBoolean("ephemera.diag.gl");
	@Unique private GlEncoderBridge ephemera$deferredGlEncoder;

	@Inject(method = "renderFrame", at = @At("HEAD"))
	private void ephemera$pollDxgiReadyAtFrameStart(boolean advanceGameTime, CallbackInfo ci) {
		if (GlDxgiAsyncPresenter.isActive()) {
			GlDxgiAsyncPresenter.pollReadyFrames();
		} else if (VulkanDxgiAsyncPresenter.isActive()) {
			VulkanDxgiAsyncPresenter.pollReadyFrames();
		}
	}

	@WrapOperation(
		method = "renderFrame",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/CommandEncoder;submit()V"),
		require = 0
	)
	private void ephemera$onFinalSubmit(CommandEncoder encoder, Operation<Void> original) {
		EphemeraPacerRuntime.onPreSubmit();
		ephemera$deferredGlEncoder = null;
		GlEncoderBridge gl = null;
		if ((Object) encoder instanceof CommandEncoderBackendAccessor acc
			&& acc.ephemera$backend() instanceof GlEncoderBridge bridge
			&& EphemeraPacerRuntime.allowGlDeepQueue()
			&& windowSurface != null && windowSurface.isAcquired()) {
			gl = bridge;
			gl.ephemera$armDeferredRetirement();
			ephemera$deferredGlEncoder = gl;
		}
		boolean submitted = false;
		try {
			original.call(encoder);
			submitted = true;
		} finally {
			if (!submitted && gl != null) {
				ephemera$deferredGlEncoder = null;
				gl.ephemera$drainDeferredRetirement();
			}
		}
	}

	@WrapOperation(
		method = "renderFrame",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/GpuSurface;present()V")
	)
	private void ephemera$onPresent(GpuSurface surface, Operation<Void> original) {
		EphemeraPacerRuntime.onPrePresent();
		GlEncoderBridge gl = ephemera$deferredGlEncoder;
		ephemera$deferredGlEncoder = null;
		long swapStartNs = EPHEMERA$DIAG_GL && gl != null ? System.nanoTime() : 0L;
		try {
			original.call(surface);
		} finally {
			if (gl != null) {
				if (EPHEMERA$DIAG_GL && swapStartNs != 0L) {
					gl.ephemera$recordDiagSwap(System.nanoTime() - swapStartNs);
				}
				if (GlDxgiAsyncPresenter.isActive()) {
					GlDxgiAsyncPresenter.pollReadyFrames();
					gl.ephemera$markSubmitCompletedThrough(GlDxgiAsyncPresenter.completedPriorSubmitIndex());
				}
				gl.ephemera$drainDeferredRetirement();
			}
		}
		EphemeraPacerRuntime.onPostPresent();
	}

	@Inject(method = "renderFrame", at = @At("RETURN"))
	private void ephemera$drainSkippedGlRetirement(boolean advanceGameTime, CallbackInfo ci) {
		GlEncoderBridge gl = ephemera$deferredGlEncoder;
		if (gl != null) {
			ephemera$deferredGlEncoder = null;
			if (GlDxgiAsyncPresenter.isActive()) {
				GlDxgiAsyncPresenter.pollReadyFrames();
				gl.ephemera$markSubmitCompletedThrough(GlDxgiAsyncPresenter.completedPriorSubmitIndex());
			}
			gl.ephemera$drainDeferredRetirement();
		}
	}
}
