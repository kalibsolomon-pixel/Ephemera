package com.ephemera.mixin.client.engine;

import com.mojang.blaze3d.platform.SDLEventHandler;
import org.lwjgl.sdl.SDL_Event;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(SDLEventHandler.class)
public interface SdlMouseMotionInvoker {
	@Invoker("handleMouseMotionEvent")
	void ephemera$handleMotion(SDL_Event event);
}
