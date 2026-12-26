package com.ephemera.mixin.client.engine;

import com.ephemera.platform.Win32BoundedPump;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.function.Consumer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Gates redundant {@code GLFW.glfwPollEvents()} calls during active buffered-raw-mouse gameplay,
 * routes eligible foreground polls through {@link Win32BoundedPump#pollGlfwInstrumented(Consumer, Object)}
 * (skipping legacy {@code WM_MOUSEMOVE} synthesis while prioritizing clicks/keys on supported
 * versions), and measures matched wall time and render-thread CPU cycles for every executed poll.
 */
@Mixin(RenderSystem.class)
abstract class RenderSystemPollEventsMixin {
	@Unique
	private static final Consumer<Operation<Void>> EPHEMERA$INVOKE_ORIGINAL = Operation::call;

	@WrapOperation(
		method = "pollEvents",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwPollEvents()V")
	)
	private static void ephemera$gateAndMeasureWin32PollEvents(Operation<Void> original) {
		Win32BoundedPump.pollGlfwInstrumented(EPHEMERA$INVOKE_ORIGINAL, original);
	}
}
