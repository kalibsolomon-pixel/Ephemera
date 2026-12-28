package com.ephemera.platform;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.mixin.client.culling.EntityRendererAccessor;
import com.ephemera.render.backend.GlDxgiAsyncPresenter;
import com.ephemera.render.culling.FastShadowCache;
import com.mojang.blaze3d.platform.Monitor;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.glfw.GLFWVidMode;
import org.lwjgl.system.MemoryStack;

/** What the shared classes need from 1.21.11 and 26.1.2: OpenGL only, windows and mice from GLFW. */
public final class RenderPlatform {
	// Limit automatic recovery to the 26.2 GLFW playtest until the legacy input paths are validated.
	static final boolean DXGI_POLL_RECOVERY = false;
	static boolean dxgiOwnsPoll() { return false; }
	private RenderPlatform() {}

	// These two versions have no Vulkan.
	public static boolean awaitVulkanAcquireReady() { return false; }
	/** Pre-input wait is a no-op on OpenGL (blits after render, so CPU rendering overlaps DXGI). */
	public static long awaitDxgiSlotBeforeInput(boolean uncappedGameplay) {
		return 0L;
	}
	public static boolean isVulkanAsyncPresentActive() { return false; }
	public static void holdVulkanPresentSpinUntil(long deadlineNs) {}
	public static boolean awaitVulkanLowLatencyPreFrame(boolean nextFrameIsTick, boolean uncappedGameplay) { return false; }
	public static void skipVulkanLowLatencyPreFrame() {}
	public static boolean isVulkanNativeLowLatencyActive() { return false; }
	public static long vulkanEstimatedGpuBusyNs() { return 0L; }
	public static boolean hasVulkanEncoder() { return false; }
	public static boolean isVulkanFifoLatestReadyActive() { return false; }
	public static void invalidateSurfaceConfiguration(Minecraft mc) {}

	/** Resolves the native Win32 HWND for a GLFW window handle, or 0 outside Windows. */
	public static long nativeWindowHandle(long window) {
		return Win32DisplayRuntime.IS_WINDOWS && window != 0L ? GLFWNativeWin32.glfwGetWin32Window(window) : 0L;
	}

	public static boolean supportsRawMouseInput() {
		return Win32DisplayRuntime.IS_WINDOWS;
	}

	public static boolean isRawMouseInputEnabled(Minecraft mc) {
		return mc != null && mc.options != null && mc.options.rawMouseInput().get();
	}

	public static void updateRawMouseInput(Minecraft mc, boolean enabled) {
		if (mc != null && mc.getWindow() != null) {
			mc.getWindow().updateRawMouseInput(enabled);
		}
	}

	/** The mouse is always read just before the camera moves. */
	public static boolean canDeferMouse(Minecraft mc, EphemeraConfig cfg) {
		return false;
	}

	public static void refreshLateMouse(Minecraft mc) {}

	public static void pollInputEvents(Minecraft mc) {
		Win32BoundedPump.pollGlfwInstrumented(GLFW::glfwPollEvents);
	}

	public static String deviceBackendName() {
		return RenderSystem.tryGetDevice() != null ? "OpenGL" : null;
	}

	public static String decorateBackendName(String backend) {
		return backend;
	}

	public static boolean isWindowMinimized(Minecraft mc) {
		Window window = mc != null ? mc.getWindow() : null;
		return window != null && (window.isMinimized() || window.getWidth() == 0 || window.getHeight() == 0);
	}

	/** Of the screen the window is on, or 0 when unknown. */
	public static int refreshRate(Minecraft mc) {
		Window window = mc.getWindow();
		if (window == null) return 0;
		if (Win32DisplayRuntime.IS_WINDOWS && RenderSystem.isOnRenderThread() && window.handle() != 0L
				&& GLFW.glfwGetWindowMonitor(window.handle()) == 0L) {
			long primary = GLFW.glfwGetPrimaryMonitor();
			GLFWVidMode mode = primary == 0L ? null : GLFW.glfwGetVideoMode(primary);
			if (mode != null && mode.refreshRate() > 0) {
				try (MemoryStack stack = MemoryStack.stackPush()) {
					var x = stack.mallocInt(1);
					var y = stack.mallocInt(1);
					GLFW.glfwGetMonitorPos(primary, x, y);
					if (Win32DisplayRuntime.containsWindow(x.get(0), y.get(0), mode.width(), mode.height(),
							window.getX(), window.getY(), window.getScreenWidth(), window.getScreenHeight())) {
						return mode.refreshRate();
					}
				}
			}
		}
		Monitor monitor = window.findBestMonitor();
		if (monitor != null) {
			int rate = monitor.getCurrentMode().getRefreshRate();
			if (rate > 0) return rate;
		}
		return window.getRefreshRate();
	}

	/** The renderer's culling box for {@code entity} at its current position. */
	public static AABB cullingBox(EntityRenderer<?, ?> renderer, Entity entity) {
		return ((EntityRendererAccessor) renderer).ephemera$cullingBox(entity);
	}

	/** The game's own sampler settings stay in charge of the block textures. */
	public static void refreshBlockAtlasAnisotropy() {}

	public static void onFrameHead() {
		if (GlDxgiAsyncPresenter.isActive()) {
			GlDxgiAsyncPresenter.pollReadyFrames();
		}
	}

	public static void onRenderFrameEnd() {
		if (GlDxgiAsyncPresenter.isActive()) {
			GlDxgiAsyncPresenter.pollReadyFrames();
		}
	}

	/** Another world, or none. */
	public static void onLevelReset() {
		PollingRateService.onLifecycleTransition();
		if (RenderSystem.isOnRenderThread()) {
			GlDxgiAsyncPresenter.invalidateSourceBinding();
		}
		FastShadowCache.invalidate();
	}

	/** Shows a folder in the file manager. */
	public static void openFolder(java.nio.file.Path folder) {
		net.minecraft.util.Util.getPlatform().openPath(folder);
	}

	/** Displays a non-intrusive system toast notification on the client. */
	public static void showSystemToast(
		Minecraft mc,
		net.minecraft.client.gui.components.toasts.SystemToast.SystemToastId id,
		net.minecraft.network.chat.Component title,
		net.minecraft.network.chat.Component body
	) {
		if (mc != null && mc.getToastManager() != null) {
			net.minecraft.client.gui.components.toasts.SystemToast.add(mc.getToastManager(), id, title, body);
		}
	}

	/** True when the Windows GLFW bounded non-WM_MOUSEMOVE poll pump is enabled on this version. */
	public static boolean isBoundedWin32PollActive() {
		return Win32BoundedPump.isEnabled();
	}

	/** Runs the bounded Win32 poll pump when supported on this version. */
	public static boolean tryBoundedWin32Poll(com.ephemera.core.platform.BoundedPumpPolicy.PollMetrics metrics) {
		return Win32BoundedPump.tryPoll(metrics);
	}

	/** Forces the next OS event poll to run vanilla {@code glfwPollEvents()}. */
	public static void forceVanillaNextPoll() {
		Win32BoundedPump.forceVanillaNextPoll();
	}

	/** Clears the one-shot vanilla poll flag after vanilla {@code glfwPollEvents()} finishes. */
	public static void clearForceVanillaNextPoll() {
		Win32BoundedPump.clearForceVanillaNextPoll();
	}

	/** Effective mouse resampling status for GLFW-based builds (requires buffered raw mouse input). */
	public static String mouseResamplingState(boolean bufferedActive) {
		if (!com.ephemera.EphemeraCommon.config().windowsMouseResampling) {
			return "off";
		}
		return bufferedActive ? "active" : "inactive(buffered=false)";
	}

	/** True when Ephemera's Win32 off-thread raw mouse worker currently owns mouse input delivery. */
	public static boolean ownsBufferedRawMouse(Minecraft mc, EphemeraConfig cfg) {
		return cfg != null
			&& cfg.windowsBufferedRawMouseInput
			&& Win32BufferedRawMouse.isSupported()
			&& isRawMouseInputEnabled(mc)
			&& (Win32BufferedRawMouse.isActive() || Win32BufferedRawMouse.isRequested());
	}

	/** SDL3 resampling does not apply to GLFW-based legacy builds. */
	public static boolean ownsSdlMouseResampling(EphemeraConfig cfg) {
		return false;
	}
}
