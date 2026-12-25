package com.ephemera.mixin.client.engine;

import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Throttles redundant {@code GLFW.glfwPollEvents()} calls on Windows via a pure user-mode 250 us
 * interval (zero {@code GetQueueStatus} kernel syscalls) and records render-thread CPU cycles
 * across executed polls for {@link FrameStallDiagnostics} so native poll stalls cleanly separate
 * kernel blocking/preemption from CPU spinning.
 */
@Mixin(RenderSystem.class)
abstract class RenderSystemPollEventsMixin {
	@WrapOperation(
		method = "pollEvents",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwPollEvents()V")
	)
	private static void ephemera$gateAndMeasureWin32PollEvents(Operation<Void> original) {
		FrameStallDiagnostics.markPollCyclesOwnedByMixin();
		if (!Win32DisplayRuntime.shouldRunGlfwPollEvents()) {
			return;
		}
		long startCycles = FrameStallDiagnostics.isEnabled() ? Win32DisplayRuntime.renderThreadCyclesFast() : 0L;
		try {
			original.call();
		} finally {
			if (startCycles != 0L) {
				long endCycles = Win32DisplayRuntime.renderThreadCyclesFast();
				if (endCycles > startCycles) {
					FrameStallDiagnostics.addPollCycles(endCycles - startCycles);
				}
			}
		}
	}
}
