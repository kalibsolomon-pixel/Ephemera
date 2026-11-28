package com.ephemera.mixin.client.backend;

import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.backend.opengl.GlSurface;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Preserves vanilla's strict tear-free OpenGL VSync interval ({@code 1} instead of late-swap
 * tearing {@code -1}) and notifies {@link EphemeraPacerRuntime} whenever the GL surface
 * reconfigures so hardware VSync effectiveness is freshly evaluated.
 */
@Mixin(GlSurface.class)
abstract class GlSurfaceMixin {
	@Inject(method = "configure", at = @At("RETURN"))
	private void ephemera$noteConfigure(GpuSurface.Configuration config, CallbackInfo ci) {
		EphemeraPacerRuntime.onSurfaceConfigured();
	}
}
