package com.ephemera.mixin.client.ui;

import com.ephemera.platform.FullscreenOption;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.GpuBackend;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** A game that starts in borderless fullscreen does not enter exclusive mode first. */
@Mixin(Window.class)
abstract class WindowStartupModeMixin {
	@WrapOperation(method = "<init>", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/platform/Window;createWindow(Lcom/mojang/blaze3d/systems/GpuBackend;IILjava/lang/String;J)J"))
	private long ephemera$start(Window self, GpuBackend backend, int width, int height, String title, long monitor, Operation<Long> original) {
		return original.call(self, backend, width, height, title, FullscreenOption.wantsBorderless() ? 0L : monitor);
	}
}
