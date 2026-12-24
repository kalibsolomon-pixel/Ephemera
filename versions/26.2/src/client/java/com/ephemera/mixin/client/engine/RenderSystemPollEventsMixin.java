package com.ephemera.mixin.client.engine;

import com.ephemera.platform.Win32DisplayRuntime;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Skips redundant {@code GLFW.glfwPollEvents()} kernel syscalls on Windows during focused uncapped
 * in-world frames when {@code GetQueueStatus(0x1CFF)} confirms the thread's Win32 message queue is
 * empty (with a 4 ms forced-poll ceiling), while preserving vanilla's {@code pollEventsWaitStart}
 * and {@code pollingEvents} freeze-detection state.
 */
@Mixin(RenderSystem.class)
abstract class RenderSystemPollEventsMixin {
	@WrapWithCondition(
		method = "pollEvents",
		at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwPollEvents()V")
	)
	private static boolean ephemera$gateWin32PollEvents() {
		return Win32DisplayRuntime.shouldRunGlfwPollEvents();
	}
}
