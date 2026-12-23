package com.ephemera.mixin.client.ui;

import com.ephemera.platform.FullscreenOption;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.platform.Window;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** A game that starts in borderless fullscreen does not enter exclusive mode first. */
@Mixin(Window.class)
abstract class WindowStartupModeMixin {
	@WrapOperation(method = "<init>", at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/glfw/GLFW;glfwCreateWindow(IILjava/lang/CharSequence;JJ)J", remap = false))
	private long ephemera$start(int width, int height, CharSequence title, long monitor, long share, Operation<Long> original) {
		return original.call(width, height, title, FullscreenOption.wantsBorderless() ? 0L : monitor, share);
	}
}
