package com.ephemera.mixin.client.engine;

import com.ephemera.platform.SdlMouseInput;
import com.mojang.blaze3d.platform.SDLEventHandler;
import org.lwjgl.sdl.SDL_Event;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Both normal and late motion pass through this handler on the client thread. */
@Mixin(SDLEventHandler.class)
abstract class SdlMotionEventMixin {
	@Inject(method = "handleMouseMotionEvent", at = @At("HEAD"))
	private void ephemera$startMotion(SDL_Event event, CallbackInfo ci) {
		SdlMouseInput.begin(event);
	}

	@Inject(method = "handleMouseMotionEvent", at = @At("RETURN"))
	private void ephemera$endMotion(SDL_Event event, CallbackInfo ci) {
		SdlMouseInput.end();
	}

	@Inject(method = {"handleMouseButtonEvent", "handleMouseWheelEvent", "handleKeyEvent"}, at = @At("HEAD"))
	private void ephemera$inputBoundary(SDL_Event event, CallbackInfo ci) {
		SdlMouseInput.inputBoundary(event);
	}
}
