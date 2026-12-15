package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.mojang.blaze3d.systems.GpuSurface;
import java.util.Collection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Selects optimal tear-free Vulkan presentation modes:
 * <ul>
 *   <li>With VSync on, prefers strict tear-free {@link GpuSurface.PresentMode#FIFO} over
 *       {@code FIFO_RELAXED} (which tears on Windows Vulkan WSI / AMD drivers).</li>
 *   <li>With VSync off and {@code backendVulkanMailboxUncapped} enabled, prefers
 *       {@link GpuSurface.PresentMode#MAILBOX} over {@code IMMEDIATE} when supported by the
 *       surface (Vulkan), keeping uncapped render throughput with tear-free latest-frame scanout.</li>
 * </ul>
 */
@Mixin(GpuSurface.PresentMode.class)
abstract class GpuSurfacePresentModeMixin {
	@Inject(method = "getSupportedVsyncMode", at = @At("HEAD"), cancellable = true)
	private static void ephemera$selectOptimalPresentMode(Collection<GpuSurface.PresentMode> supported, boolean vsync,
														  CallbackInfoReturnable<GpuSurface.PresentMode> cir) {
		if (supported == null) {
			return;
		}
		boolean effectiveVsync = vsync && !EphemeraPacerRuntime.auroraForcesVsyncOff();
		if (effectiveVsync) {
			if (supported.contains(GpuSurface.PresentMode.FIFO)) {
				cir.setReturnValue(GpuSurface.PresentMode.FIFO);
			}
		} else if (EphemeraCommon.config().backendVulkanMailboxUncapped
			&& supported.contains(GpuSurface.PresentMode.MAILBOX)) {
			cir.setReturnValue(GpuSurface.PresentMode.MAILBOX);
		} else if (vsync && !effectiveVsync && supported.contains(GpuSurface.PresentMode.IMMEDIATE)) {
			cir.setReturnValue(GpuSurface.PresentMode.IMMEDIATE);
		}
	}
}
