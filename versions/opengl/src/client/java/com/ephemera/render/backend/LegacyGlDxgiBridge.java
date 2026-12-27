package com.ephemera.render.backend;

import com.ephemera.platform.BorderlessFlipWindow;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL32C;

/**
 * Coordinates {@link GlDxgiAsyncPresenter} for OpenGL-only Minecraft releases (26.1.2 and 1.21.11)
 * that present directly via {@code GlCommandEncoder.presentTexture} + {@code GLFW.glfwSwapBuffers}
 * without a modern {@code GpuSurface} or submit-indexed fence ring.
 *
 * <p>Because skipping {@code glfwSwapBuffers} removes the OpenGL driver's implicit swapchain
 * backpressure on these versions, this bridge also maintains an explicit 3-deep GL fence ring
 * ({@link #MAX_GPU_FRAMES_IN_FLIGHT}) so queued GPU work stays strictly bounded under heavy load
 * while remaining stall-free at high uncapped framerates.
 */
public final class LegacyGlDxgiBridge {
	private static final int MAX_GPU_FRAMES_IN_FLIGHT = Math.max(2, Math.min(4,
		Integer.getInteger("ephemera.gl.legacyMaxInFlight", 3)));
	private static final long THROTTLE_WAIT_TIMEOUT_NS = 500_000_000L;

	private static boolean vsyncKnown;
	private static boolean vsyncEnabled;
	private static boolean dxgiPresentedThisFrame;
	private static final long[] throttleFences = new long[MAX_GPU_FRAMES_IN_FLIGHT];
	private static int throttleCursor;

	private LegacyGlDxgiBridge() {}

	public static void onVsyncChanged(boolean vsync) {
		vsyncKnown = true;
		vsyncEnabled = vsync;
		if (vsync) {
			deleteThrottleFences();
			GlDxgiAsyncPresenter.hideAndDrain();
		}
	}

	/**
	 * Attempts to present {@code textureView} asynchronously via DXGI Flip-Model.
	 *
	 * @param resetGlState version-specific scissor/viewport/depthMask/colorMask setup matching vanilla
	 * @return {@code true} if the frame was blitted and queued to DXGI (caller cancels native blit)
	 */
	public static boolean tryPresentTexture(GpuTextureView textureView, Runnable resetGlState) {
		dxgiPresentedThisFrame = false;
		if (!GlDxgiAsyncPresenter.isEnabled()) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.getWindow() == null || textureView == null || !(textureView.texture() instanceof GlTexture glTex)) {
			beforeNativeSwap();
			return false;
		}
		boolean vsync = vsyncKnown ? vsyncEnabled : (mc.options != null && mc.options.enableVsync().get());
		boolean owns = GlDxgiAsyncPresenter.ownsCurrentFrame();
		boolean uncappedGameplay = !vsync && EphemeraPacerRuntime.allowGlDeepQueue()
			&& (owns || !EphemeraPacerRuntime.isTransientDxgiState(mc));
		boolean stickyTransient = !uncappedGameplay && !vsync && owns
			&& EphemeraPacerRuntime.canStayOnDxgiForTransientFrame(mc);
		if (!uncappedGameplay && !stickyTransient) {
			beforeNativeSwap();
			return false;
		}
		Window win = mc.getWindow();
		if (win.isMinimized() || isExclusiveFullscreen(win)) {
			beforeNativeSwap();
			return false;
		}
		int swapW = win.getWidth();
		int swapH = win.getHeight();
		int texW = textureView.getWidth(0);
		int texH = textureView.getHeight(0);
		if (swapW <= 0 || swapH <= 0 || texW != swapW || texH != swapH) {
			beforeNativeSwap();
			return false;
		}
		if (!retireOldestFenceBeforeBlit()) {
			return false;
		}
		resetGlState.run();
		if (GlDxgiAsyncPresenter.tryBlitAndQueue(
			win.handle(),
			glTex,
			glTex.glId(),
			texW,
			texH,
			swapW,
			swapH,
			true,
			false,
			0L,
			EphemeraPacerRuntime.needsDxgiPromptDisplay(mc)
		)) {
			if (!recordCurrentFrameFence()) {
				return false;
			}
			dxgiPresentedThisFrame = true;
			return true;
		}
		beforeNativeSwap();
		return false;
	}

	/** Hides and drains DXGI BEFORE a native WGL blit/swap so glfwSwapBuffers never runs under a visible child HWND. */
	private static void beforeNativeSwap() {
		deleteThrottleFences();
		if (GlDxgiAsyncPresenter.needsDrainForNative()) {
			GlDxgiAsyncPresenter.hideAndDrain();
		} else {
			GlDxgiAsyncPresenter.noteNativeFrame();
		}
	}

	/** Returns true once per DXGI-presented frame so the swap hook suppresses {@code glfwSwapBuffers}. */
	public static boolean consumeDxgiPresented() {
		if (dxgiPresentedThisFrame) {
			dxgiPresentedThisFrame = false;
			if (GlDxgiAsyncPresenter.isActive()) {
				GlDxgiAsyncPresenter.pollReadyFrames();
			}
			return true;
		}
		return false;
	}

	/** Runs immediately after a native {@code glfwSwapBuffers} so the child HWND hides with zero flash. */
	public static void afterNativeSwap() {
		deleteThrottleFences();
		if (GlDxgiAsyncPresenter.needsDrainForNative()) {
			GlDxgiAsyncPresenter.hideAndDrain();
		} else {
			GlDxgiAsyncPresenter.noteNativeFrame();
		}
	}

	/** Releases all GL throttle fences and DXGI resources before GLFW destroys the window and GL context. */
	public static void onWindowClose() {
		dxgiPresentedThisFrame = false;
		deleteThrottleFences();
		GlDxgiAsyncPresenter.destroy();
	}

	private static boolean retireOldestFenceBeforeBlit() {
		int idx = throttleCursor;
		long old = throttleFences[idx];
		if (old == 0L) {
			return true;
		}
		int status = GL32C.glClientWaitSync(old, 0, 0L);
		if (status == GL32C.GL_TIMEOUT_EXPIRED) {
			status = GL32C.glClientWaitSync(old, GL32C.GL_SYNC_FLUSH_COMMANDS_BIT, THROTTLE_WAIT_TIMEOUT_NS);
		}
		GL32C.glDeleteSync(old);
		throttleFences[idx] = 0L;
		if (status != GL32C.GL_ALREADY_SIGNALED && status != GL32C.GL_CONDITION_SATISFIED) {
			deleteThrottleFences();
			GlDxgiAsyncPresenter.hideAndDrain();
			return false;
		}
		return true;
	}

	private static boolean recordCurrentFrameFence() {
		long fence = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
		if (fence == 0L) {
			deleteThrottleFences();
			GlDxgiAsyncPresenter.hideAndDrain();
			return false;
		}
		throttleFences[throttleCursor] = fence;
		throttleCursor = (throttleCursor + 1) % throttleFences.length;
		return true;
	}

	private static void deleteThrottleFences() {
		boolean hasGl = false;
		try {
			hasGl = GL.getCapabilities() != null;
		} catch (Throwable ignored) {
		}
		for (int i = 0; i < throttleFences.length; i++) {
			long f = throttleFences[i];
			if (f != 0L) {
				if (hasGl) {
					GL32C.glDeleteSync(f);
				}
				throttleFences[i] = 0L;
			}
		}
		throttleCursor = 0;
	}

	private static boolean isExclusiveFullscreen(Window win) {
		if (Win32DisplayRuntime.isBorderlessActive()) {
			return false;
		}
		return (Object) win instanceof BorderlessFlipWindow bfw && bfw.ephemera$isExclusiveFullscreen();
	}
}
