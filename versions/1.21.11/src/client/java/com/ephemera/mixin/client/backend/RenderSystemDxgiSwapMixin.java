package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.LegacyGlDxgiBridge;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Suppresses only {@code GLFW.glfwSwapBuffers} inside 1.21.11's {@code RenderSystem.flipFrame}
 * when DXGI queued the current frame, preserving both {@code pollEvents()} calls, Tesselator
 * clearing, Tracy frame capture, dynamic uniform rotation, and {@code LevelRenderer.endFrame()}.
 */
@Mixin(RenderSystem.class)
abstract class RenderSystemDxgiSwapMixin {
	@WrapOperation(
		method = "flipFrame",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwSwapBuffers(J)V")
	)
	private static void ephemera$skipNativeSwapWhenDxgiPresented(long window, Operation<Void> original) {
		if (LegacyGlDxgiBridge.consumeDxgiPresented()) {
			return;
		}
		original.call(window);
		LegacyGlDxgiBridge.afterNativeSwap();
	}
}
