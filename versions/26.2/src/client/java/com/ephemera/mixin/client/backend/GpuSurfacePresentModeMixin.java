package com.ephemera.mixin.client.backend;

import com.mojang.blaze3d.systems.GpuSurface;
import java.util.Collection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prefers strict tear-free {@link GpuSurface.PresentMode#FIFO} over {@code FIFO_RELAXED} when
 * VSync is enabled on Minecraft 26.2, matching Minecraft 26.3's {@code PRESENT_MODES_VSYNC}.
 *
 * <p>On Windows Vulkan WSI (notably AMD drivers with DXGI Independent Flip),
 * {@code VK_PRESENT_MODE_FIFO_RELAXED_KHR} presents with {@code SyncInterval=0, AllowsTearing=1},
 * producing continuous tearing and failing to pace frames to VBlank.
 */
@Mixin(GpuSurface.PresentMode.class)
abstract class GpuSurfacePresentModeMixin {
	@Inject(method = "getSupportedVsyncMode", at = @At("HEAD"), cancellable = true)
	private static void ephemera$preferStrictFifo(Collection<GpuSurface.PresentMode> supported, boolean vsync,
												  CallbackInfoReturnable<GpuSurface.PresentMode> cir) {
		if (vsync && supported != null && supported.contains(GpuSurface.PresentMode.FIFO)) {
			cir.setReturnValue(GpuSurface.PresentMode.FIFO);
		}
	}
}
