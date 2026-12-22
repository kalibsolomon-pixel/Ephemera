package benchprobe;

import org.lwjgl.glfw.GLFW;

/** What the benchmark asks of its own window. */
final class WindowOps {
	private WindowOps() {}

	static void onTop(long window, boolean on) {
		int wanted = on ? GLFW.GLFW_TRUE : GLFW.GLFW_FALSE;
		if (GLFW.glfwGetWindowAttrib(window, GLFW.GLFW_FLOATING) != wanted) {
			GLFW.glfwSetWindowAttrib(window, GLFW.GLFW_FLOATING, wanted);
		}
	}

	static void focus(long window) {
		GLFW.glfwFocusWindow(window);
	}

	static void hide(long window) {
		GLFW.glfwHideWindow(window);
	}

	static boolean focused(long window) {
		return GLFW.glfwGetWindowAttrib(window, GLFW.GLFW_FOCUSED) == GLFW.GLFW_TRUE;
	}
}
