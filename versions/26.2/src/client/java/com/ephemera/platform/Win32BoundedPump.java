package com.ephemera.platform;

import com.ephemera.core.platform.BoundedPumpPolicy;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.system.JNI;
import org.lwjgl.system.Pointer;
import org.lwjgl.system.windows.MSG;
import org.lwjgl.system.windows.User32;
import org.lwjgl.system.windows.WindowsLibrary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Windows GLFW bounded message pump for GLFW-based Windows releases (1.21.11, 26.1.2, 26.2) during
 * active grabbed gameplay with {@link Win32BufferedRawMouse} active.
 *
 * <p>Uses filtered {@code PeekMessageW} ranges that skip {@code WM_MOUSEMOVE} ({@code 0x0200}) so
 * 4–8 kHz legacy mouse-move synthesis cannot stall the render thread while Ephemera's off-thread
 * {@code GetRawInputBuffer} reader handles camera motion. Any lifecycle, focus, reclaim,
 * {@code WM_QUIT}, sticky-keys, stuck Shift/Win, or sustained budget-starvation condition
 * immediately hands off to vanilla {@code GLFW.glfwPollEvents()}.
 *
 * <p>Opt in with {@code -Dephemera.win32.boundedPoll=true}. Filtered polling can cause
 * periodic multi-millisecond handoffs to GLFW even when no mouse reports arrive.
 * With the override absent, use the ordered, unfiltered budget from the first eligible
 * 26.2 DXGI poll on either backend. The initial handoff on grab/focus changes always uses GLFW.
 */
public final class Win32BoundedPump {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/Win32Pump");
	private static final boolean CONFIGURED_ENABLED = Boolean.getBoolean("ephemera.win32.boundedPoll");
	private static final boolean AUTO = RenderPlatform.DXGI_POLL_RECOVERY
		&& System.getProperty("ephemera.win32.boundedPoll") == null;
	private static final boolean SUPPORTED =
		Win32DisplayRuntime.IS_WINDOWS && Pointer.POINTER_SIZE == 8 && (CONFIGURED_ENABLED || AUTO);

	private static final int VK_LSHIFT = 0xA0;
	private static final int VK_RSHIFT = 0xA1;
	private static final int VK_LWIN = 0x5B;
	private static final int VK_RWIN = 0x5C;

	private static final BoundedPumpPolicy POLICY = new BoundedPumpPolicy();
	private static final BoundedPumpPolicy.PollMetrics INSTRUMENTED_METRICS = new BoundedPumpPolicy.PollMetrics();

	private static volatile boolean sessionDisabled;
	private static boolean initialized;
	private static boolean forceVanillaNext;
	private static boolean inPoll;
	private static WindowsLibrary user32Lib;
	private static long pGetKeyState;
	private static long pPostQuitMessage;
	private static MSG msg;
	private static MSG moveMsg;
	private static long cachedWindowHandle;

	private static final BoundedPumpPolicy.Ops OPS = new BoundedPumpPolicy.Ops() {
		@Override
		public long nanoTime() {
			return System.nanoTime();
		}

		@Override
		public boolean isEligible() {
			return checkEligible();
		}

		@Override
		public boolean hasStuckModifierKey() {
			return checkStuckModifierKey();
		}

		@Override
		public boolean peekNoRemove(int filterMin, int filterMax) {
			return User32.PeekMessage(msg, 0L, filterMin, filterMax, User32.PM_NOREMOVE);
		}

		@Override
		public boolean peekRemove(int filterMin, int filterMax) {
			return User32.PeekMessage(msg, 0L, filterMin, filterMax, User32.PM_REMOVE);
		}

		@Override
		public int lastMessage() {
			return msg.message();
		}

		@Override
		public long lastWParam() {
			return msg.wParam();
		}

		@Override
		public void dispatchLast() {
			User32.TranslateMessage(msg);
			User32.DispatchMessage(msg);
		}

		@Override
		public void repostQuit(long exitCode) {
			if (pPostQuitMessage != 0L) {
				JNI.invokeV((int) exitCode, pPostQuitMessage);
			}
		}

		@Override
		public int discardPendingMouseMove() {
			if (!User32.PeekMessage(moveMsg, 0L, BoundedPumpPolicy.WM_MOUSEMOVE, BoundedPumpPolicy.WM_MOUSEMOVE, User32.PM_REMOVE)) {
				return BoundedPumpPolicy.DISCARD_NONE;
			}
			int id = moveMsg.message();
			if (id == BoundedPumpPolicy.WM_QUIT) {
				repostQuit(moveMsg.wParam());
				return BoundedPumpPolicy.DISCARD_WM_QUIT;
			}
			if (id == BoundedPumpPolicy.WM_MOUSEMOVE) {
				return BoundedPumpPolicy.DISCARD_REMOVED;
			}
			User32.TranslateMessage(moveMsg);
			User32.DispatchMessage(moveMsg);
			return BoundedPumpPolicy.DISCARD_OTHER;
		}
	};

	private Win32BoundedPump() {}

	public static boolean isEnabled() {
		return SUPPORTED && !sessionDisabled && (CONFIGURED_ENABLED || recoveryEligible());
	}

	private static boolean recoveryEligible() {
		return Win32DisplayRuntime.isPollEventsGateArmed() && Win32BufferedRawMouse.isActive()
			&& !forceVanillaNext && RenderPlatform.dxgiOwnsPoll();
	}

	private static String vanillaReason(boolean attempted) {
		if (forceVanillaNext) return "transition";
		if (sessionDisabled || !SUPPORTED) return "disabled";
		if (attempted) return "handoff";
		if (!Win32BufferedRawMouse.isActive()) return "unbuffered";
		if (!Win32DisplayRuntime.isPollEventsGateArmed()) return "gate";
		return "native";
	}

	/** Forces the next poll to run vanilla {@code glfwPollEvents()} (e.g. after WM_INPUT reclaim or transition). */
	public static void forceVanillaNextPoll() {
		forceVanillaNext = true;
		if (AUTO) POLICY.reset();
	}

	/** Clears the one-shot vanilla handoff flag once vanilla {@code glfwPollEvents()} has completed. */
	public static void clearForceVanillaNextPoll() {
		forceVanillaNext = false;
	}

	/**
	 * Runs the bounded Win32 message pump if eligible.
	 *
	 * @return {@code true} if the bounded pump handled this poll cleanly (skip vanilla
	 *         {@code glfwPollEvents()}); {@code false} if caller must run vanilla
	 *         {@code glfwPollEvents()} immediately in this same poll.
	 */
	public static boolean tryPoll(BoundedPumpPolicy.PollMetrics metrics) {
		metrics.reset();
		if (!isEnabled() || inPoll || !RenderSystem.isOnRenderThread()) {
			return false;
		}
		if (!ensureInitialized()) {
			return false;
		}
		inPoll = true;
		try {
			return AUTO ? POLICY.pollOrdered(OPS, metrics) : POLICY.poll(OPS, metrics);
		} catch (Throwable t) {
			sessionDisabled = true;
			metrics.reset();
			LOGGER.warn("Win32 bounded message pump disabled after exception; propagating to crash handler: {}",
				t.toString());
			if (t instanceof Error err) {
				throw err;
			}
			if (t instanceof RuntimeException re) {
				throw re;
			}
			throw new RuntimeException(t);
		} finally {
			inPoll = false;
		}
	}

	private static boolean ensureInitialized() {
		if (initialized) {
			return !sessionDisabled && msg != null && moveMsg != null;
		}
		initialized = true;
		try {
			user32Lib = new WindowsLibrary("user32");
			pGetKeyState = user32Lib.getFunctionAddress("GetKeyState");
			pPostQuitMessage = user32Lib.getFunctionAddress("PostQuitMessage");
			if (pGetKeyState == 0L || pPostQuitMessage == 0L) {
				sessionDisabled = true;
				LOGGER.debug("Win32 bounded pump unavailable (missing user32 exports)");
				return false;
			}
			msg = MSG.calloc();
			moveMsg = MSG.calloc();
			LOGGER.info("Enabled bounded Win32 message pump for off-thread raw mouse gameplay");
			return true;
		} catch (Throwable t) {
			sessionDisabled = true;
			LOGGER.warn("Failed to initialize Win32 bounded message pump: {}", t.toString());
			return false;
		}
	}

	private static boolean checkEligible() {
		if (!SUPPORTED || sessionDisabled || forceVanillaNext || !Win32BufferedRawMouse.isActive()
			|| (AUTO && !recoveryEligible())) {
			cachedWindowHandle = 0L;
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null
			|| mc.level == null
			|| !mc.isWindowActive()
			|| mc.isPaused()
			|| mc.gui == null
			|| mc.gui.screen() != null
			|| mc.gui.overlay() != null
			|| mc.mouseHandler == null
			|| !mc.mouseHandler.isMouseGrabbed()
			|| mc.getWindow() == null
			|| RenderPlatform.isWindowMinimized(mc)) {
			cachedWindowHandle = 0L;
			return false;
		}
		long handle = mc.getWindow().handle();
		if (handle == 0L) {
			cachedWindowHandle = 0L;
			return false;
		}
		if (GLFW.glfwGetInputMode(handle, GLFW.GLFW_CURSOR) != GLFW.GLFW_CURSOR_DISABLED
			|| GLFW.glfwGetInputMode(handle, GLFW.GLFW_RAW_MOUSE_MOTION) != GLFW.GLFW_TRUE
			|| GLFW.glfwGetInputMode(handle, GLFW.GLFW_STICKY_KEYS) != GLFW.GLFW_FALSE) {
			cachedWindowHandle = 0L;
			return false;
		}
		cachedWindowHandle = handle;
		return true;
	}

	private static boolean checkStuckModifierKey() {
		long handle = cachedWindowHandle;
		if (handle == 0L || pGetKeyState == 0L) {
			return false;
		}
		return isModifierStuck(handle, GLFW.GLFW_KEY_LEFT_SHIFT, VK_LSHIFT)
			|| isModifierStuck(handle, GLFW.GLFW_KEY_RIGHT_SHIFT, VK_RSHIFT)
			|| isModifierStuck(handle, GLFW.GLFW_KEY_LEFT_SUPER, VK_LWIN)
			|| isModifierStuck(handle, GLFW.GLFW_KEY_RIGHT_SUPER, VK_RWIN);
	}

	private static boolean isModifierStuck(long windowHandle, int glfwKey, int vk) {
		// Fast path: glfwGetKey reads GLFW's in-memory array without a syscall. Only query
		// GetKeyState when GLFW currently believes Shift or Win is held down.
		if (GLFW.glfwGetKey(windowHandle, glfwKey) != GLFW.GLFW_PRESS) {
			return false;
		}
		// Win64 GetKeyState returns SHORT in AX; bit 15 (0x8000) indicates key currently down.
		return (JNI.invokeI(vk, pGetKeyState) & 0x8000) == 0;
	}

	/**
	 * Shared instrumented GLFW poll entry point used by both {@code RenderSystem.pollEvents()}
	 * (via {@code RenderSystemPollEventsMixin}) and direct refresh polls on legacy versions
	 * ({@code 26.1.2}, {@code 1.21.11}). Applies the poll gate, bounded Win32 pump, one-shot
	 * vanilla fallback, and matched wall/cycle diagnostics identically across every call site.
	 */
	public static void pollGlfwInstrumented(Runnable vanillaPoll) {
		pollGlfwInstrumented(Runnable::run, vanillaPoll);
	}

	/** Zero-allocation overload allowing {@code @WrapOperation} callers to pass a static non-capturing invoker. */
	public static <T> void pollGlfwInstrumented(Consumer<T> vanillaPoll, T arg) {
		FrameStallDiagnostics.markPollCyclesOwnedByMixin();
		if (!Win32DisplayRuntime.shouldRunGlfwPollEvents()) {
			FrameStallDiagnostics.recordSkippedPoll();
			return;
		}
		long startNs = System.nanoTime();
		long startCycles = FrameStallDiagnostics.isEnabled() ? Win32DisplayRuntime.renderThreadCyclesFast() : 0L;
		boolean attemptedBounded = false;
		boolean ranBounded = false;
		boolean ranVanilla = false;
		long boundedEndNs = 0L;
		String vanillaPath = null;
		INSTRUMENTED_METRICS.reset();
		try {
			if (RenderPlatform.isBoundedWin32PollActive()) {
				attemptedBounded = true;
				ranBounded = RenderPlatform.tryBoundedWin32Poll(INSTRUMENTED_METRICS);
			}
			if (ranBounded) {
				if (INSTRUMENTED_METRICS.budgetExhausted) {
					Win32DisplayRuntime.forceNextPollEvents();
				}
			} else {
				if (FrameStallDiagnostics.isEnabled()) vanillaPath = vanillaReason(attemptedBounded);
				boundedEndNs = System.nanoTime();
				ranVanilla = true;
				try {
					vanillaPoll.accept(arg);
				} finally {
					RenderPlatform.clearForceVanillaNextPoll();
				}
			}
		} finally {
			long endNs = System.nanoTime();
			long wallNs = Math.max(0L, endNs - startNs);
			long boundedNs = ranBounded ? wallNs : (attemptedBounded && boundedEndNs > startNs ? boundedEndNs - startNs : 0L);
			long vanillaNs = ranVanilla && boundedEndNs > 0L ? Math.max(0L, endNs - boundedEndNs) : 0L;
			if (vanillaNs >= 1_000_000L) FrameStallDiagnostics.recordVanillaPath(vanillaPath, vanillaNs);
			long cycles = 0L;
			if (startCycles != 0L) {
				long endCycles = Win32DisplayRuntime.renderThreadCyclesFast();
				if (endCycles > startCycles) {
					cycles = endCycles - startCycles;
				}
			}
			FrameStallDiagnostics.recordExecutedPoll(
				wallNs, cycles, attemptedBounded, ranBounded, ranVanilla, boundedNs, vanillaNs, INSTRUMENTED_METRICS);
			PollingRateService.onPollCompleted(wallNs, endNs);
		}
	}
}
