package com.ephemera.mixin.client.engine;

import com.ephemera.core.platform.BoundedPumpPolicy;
import com.ephemera.platform.PollingRateService;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Gates redundant {@code GLFW.glfwPollEvents()} calls during active buffered-raw-mouse gameplay,
 * routes eligible foreground polls through {@link RenderPlatform#tryBoundedWin32Poll} (skipping
 * legacy {@code WM_MOUSEMOVE} synthesis while prioritizing clicks/keys on supported versions), and
 * measures matched wall time and render-thread CPU cycles for every executed poll.
 */
@Mixin(RenderSystem.class)
abstract class RenderSystemPollEventsMixin {
	private static final BoundedPumpPolicy.PollMetrics POLL_METRICS = new BoundedPumpPolicy.PollMetrics();

	@WrapOperation(
		method = "pollEvents",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwPollEvents()V")
	)
	private static void ephemera$gateAndMeasureWin32PollEvents(Operation<Void> original) {
		FrameStallDiagnostics.markPollCyclesOwnedByMixin();
		if (!Win32DisplayRuntime.shouldRunGlfwPollEvents()) {
			FrameStallDiagnostics.recordSkippedPoll();
			return;
		}
		long startNs = System.nanoTime();
		long startCycles = FrameStallDiagnostics.isEnabled() ? Win32DisplayRuntime.renderThreadCyclesFast() : 0L;
		boolean ranBounded = false;
		boolean ranVanilla = false;
		POLL_METRICS.reset();
		try {
			ranBounded = RenderPlatform.isBoundedWin32PollActive()
				&& RenderPlatform.tryBoundedWin32Poll(POLL_METRICS);
			if (ranBounded) {
				if (POLL_METRICS.budgetExhausted) {
					Win32DisplayRuntime.forceNextPollEvents();
				}
			} else {
				ranVanilla = true;
				try {
					original.call();
				} finally {
					RenderPlatform.clearForceVanillaNextPoll();
				}
			}
		} finally {
			long endNs = System.nanoTime();
			long wallNs = Math.max(0L, endNs - startNs);
			long cycles = 0L;
			if (startCycles != 0L) {
				long endCycles = Win32DisplayRuntime.renderThreadCyclesFast();
				if (endCycles > startCycles) {
					cycles = endCycles - startCycles;
				}
			}
			FrameStallDiagnostics.recordExecutedPoll(wallNs, cycles, ranBounded, ranVanilla, POLL_METRICS);
			PollingRateService.onPollCompleted(wallNs, endNs);
		}
	}
}
