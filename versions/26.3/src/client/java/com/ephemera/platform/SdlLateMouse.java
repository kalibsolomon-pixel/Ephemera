package com.ephemera.platform;

import com.ephemera.mixin.client.engine.SdlMouseMotionInvoker;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.sdl.SDLEvents.*;

/** Render-thread only. Let Minecraft dispatch queued movement through its normal SDL handler. */
final class SdlLateMouse {
	private SdlLateMouse() {}

	static void poll(SdlMouseMotionInvoker handler) {
		SDL_PumpEvents();
		try (var stack = MemoryStack.stackPush()) {
			// Up to one 240 Hz frame of 8 kHz reports, with bounded work after a stall.
			var events = SDL_Event.malloc(34, stack);
			int count = readMotion(events);
			for (int i = 0; i < count; i++) handler.ephemera$handleMotion(events.get(i));
		}
	}

	static int readMotion(SDL_Event.Buffer events) {
		int available = SDL_PeepEvents(events, SDL_PEEKEVENT, SDL_EVENT_FIRST, SDL_EVENT_LAST);
		int count = 0;
		// Filtering by type alone would move aim across a click, focus change or other event.
		while (count < available && events.get(count).type() == SDL_EVENT_MOUSE_MOTION) count++;
		if (count == 0) return 0;
		int limit = events.limit();
		try {
			events.limit(count);
			return SDL_PeepEvents(events, SDL_GETEVENT, SDL_EVENT_MOUSE_MOTION, SDL_EVENT_MOUSE_MOTION);
		} finally {
			events.limit(limit);
		}
	}
}
