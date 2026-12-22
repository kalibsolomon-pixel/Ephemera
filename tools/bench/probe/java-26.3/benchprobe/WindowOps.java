package benchprobe;

import org.lwjgl.sdl.SDLVideo;

/** What the benchmark asks of its own window. */
final class WindowOps {
	private WindowOps() {}

	static void onTop(long window, boolean on) {
		if ((SDLVideo.SDL_GetWindowFlags(window) & SDLVideo.SDL_WINDOW_ALWAYS_ON_TOP) != 0 != on) {
			SDLVideo.SDL_SetWindowAlwaysOnTop(window, on);
		}
	}

	static void focus(long window) {
		SDLVideo.SDL_RaiseWindow(window);
	}

	static void hide(long window) {
		SDLVideo.SDL_HideWindow(window);
	}

	static boolean focused(long window) {
		return (SDLVideo.SDL_GetWindowFlags(window) & SDLVideo.SDL_WINDOW_INPUT_FOCUS) != 0;
	}
}
