package com.ephemera.mixin.client.engine;

import com.ephemera.mixin.client.backend.CommandEncoderBackendAccessor;
import com.ephemera.render.backend.GlEncoderBridge;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.GpuSurface;
import com.mojang.blaze3d.systems.RenderSystem;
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
 * <p>On uncapped OpenGL frames, also brackets the final {@code submit()} + {@code present()} so
 * {@code GlCommandEncoder} runs {@code glfwSwapBuffers} before waiting on the oldest in-flight
 * fence and rotating transient memory (always drained on skipped/exceptional presents too).
 */
@Mixin(value = Minecraft.class, priority = 10500)
abstract class MinecraftPrePresentPacingMixin {
	@Shadow @Final private GpuSurface windowSurface;
	@Unique private static final boolean EPHEMERA$DIAG_GL = Boolean.getBoolean("ephemera.diag.gl");
	@Unique private GlEncoderBridge ephemera$deferredGlEncoder;
	@Unique private long ephemera$diagPresentStartNs;

	@Inject(
		method = "renderFrame",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/CommandEncoder;submit()V"),
		require = 0
	)
	private void ephemera$onPreSubmit(boolean advanceGameTime, CallbackInfo ci) {
		EphemeraPacerRuntime.onPreSubmit();
		ephemera$deferredGlEncoder = null;
		if (EphemeraPacerRuntime.allowGlDeepQueue() && windowSurface != null && windowSurface.isAcquired()) {
			GpuDevice device = RenderSystem.tryGetDevice();
			if (device != null) {
				CommandEncoder encoder = device.createCommandEncoder();
				if ((Object) encoder instanceof CommandEncoderBackendAccessor acc
					&& acc.ephemera$backend() instanceof GlEncoderBridge gl) {
					gl.ephemera$armDeferredRetirement();
					ephemera$deferredGlEncoder = gl;
				}
			}
		}
	}

	@Inject(
		method = "renderFrame",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/GpuSurface;present()V")
	)
	private void ephemera$onPrePresent(boolean advanceGameTime, CallbackInfo ci) {
		EphemeraPacerRuntime.onPrePresent();
		if (EPHEMERA$DIAG_GL && ephemera$deferredGlEncoder != null) {
			ephemera$diagPresentStartNs = System.nanoTime();
		}
	}

	@Inject(
		method = "renderFrame",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/GpuSurface;present()V", shift = At.Shift.AFTER)
	)
	private void ephemera$onPostPresent(boolean advanceGameTime, CallbackInfo ci) {
		GlEncoderBridge gl = ephemera$deferredGlEncoder;
		if (gl != null) {
			ephemera$deferredGlEncoder = null;
			if (EPHEMERA$DIAG_GL && ephemera$diagPresentStartNs != 0L) {
				gl.ephemera$recordDiagSwap(System.nanoTime() - ephemera$diagPresentStartNs);
				ephemera$diagPresentStartNs = 0L;
			}
			gl.ephemera$drainDeferredRetirement();
		}
		EphemeraPacerRuntime.onPostPresent();
	}

	@Inject(method = "renderFrame", at = @At("RETURN"))
	private void ephemera$drainSkippedGlRetirement(boolean advanceGameTime, CallbackInfo ci) {
		GlEncoderBridge gl = ephemera$deferredGlEncoder;
		if (gl != null) {
			ephemera$deferredGlEncoder = null;
			gl.ephemera$drainDeferredRetirement();
		}
	}
}
