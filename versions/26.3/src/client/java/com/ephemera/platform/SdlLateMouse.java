package com.ephemera.platform;

import com.ephemera.mixin.client.engine.SdlMouseMotionInvoker;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.sdl.SDLEvents.*;

/** Render-thread only. Let Minecraft dispatch queued movement through its normal SDL handler. */
final class SdlLateMouse {
	// Reuse one stack buffer. Three reads cover a 60 Hz frame at 8 kHz and bound hitch recovery.
	static final int BATCH_SIZE = 56;
	static final int MAX_BATCHES = 3;

	private SdlLateMouse() {}

	static void poll(SdlMouseMotionInvoker handler) {
		SDL_PumpEvents();
		try (var stack = MemoryStack.stackPush()) {
			var events = SDL_Event.malloc(BATCH_SIZE, stack);
			SdlMouseInput.late = true;
			try {
				for (int batch = 0; batch < MAX_BATCHES; batch++) {
					int available = SDL_PeepEvents(events, SDL_PEEKEVENT, SDL_EVENT_FIRST, SDL_EVENT_LAST);
					if (available < 0) break;
					int prefix = motionPrefix(events, available);
					int count = takeMotion(events, prefix < 0 ? ~prefix : prefix);
					for (int i = 0; i < count; i++) handler.ephemera$handleMotion(events.get(i));
					if (prefix < 0 || count != prefix) break;
					if (available < BATCH_SIZE) return;
					// A repeat can occupy the last peek slot and hide a click in the next one.
					if (count == 0) break;
				}
				// Flush at real boundaries and on incomplete reads with an unknown suffix.
				SdlMouseInput.interruptTurn();
			} finally {
				SdlMouseInput.late = false;
			}
		}
	}

	static int readMotion(SDL_Event.Buffer events) {
		int available = SDL_PeepEvents(events, SDL_PEEKEVENT, SDL_EVENT_FIRST, SDL_EVENT_LAST);
		if (available < 0) return -1;
		int prefix = motionPrefix(events, available);
		return takeMotion(events, prefix < 0 ? ~prefix : prefix);
	}

	// A complemented count marks a barrier, including one at the head of the queue.
	private static int motionPrefix(SDL_Event.Buffer events, int available) {
		int count = 0;
		for (int i = 0; i < available; i++) {
			long address = events.address(i);
			if (SDL_Event.ntype(address) == SDL_EVENT_MOUSE_MOTION) count++;
			else if (!SdlMouseInput.canPass(address)) return ~count;
		}
		return count;
	}

	private static int takeMotion(SDL_Event.Buffer events, int count) {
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
