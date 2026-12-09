package com.ephemera.platform;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.platform.Win32RawMouseParser;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.Pointer;
import org.lwjgl.system.windows.MSG;
import org.lwjgl.system.windows.User32;
import org.lwjgl.system.windows.WindowsLibrary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dedicated high-priority Windows off-thread raw mouse input reader using
 * {@code GetRawInputBuffer} on a private {@code HWND_MESSAGE} window.
 *
 * <p>Decouples high-polling-rate (1,000–8,000 Hz) raw mouse motion from the render thread's
 * {@code glfwPollEvents()} loop and GPU swap/present waits without subclassing GLFW's window
 * procedure or intercepting clicks, scroll wheel, or keyboard events. Automatically stands down
 * when Ixeris is installed, when Raw Mouse Input is disabled, or if an absolute pointer device
 * (tablet / remote desktop) is detected.
 */
public final class Win32BufferedRawMouse {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/RawMouse");

	private static final boolean SUPPORTED =
		Win32DisplayRuntime.IS_WINDOWS
			&& Pointer.POINTER_SIZE == 8
			&& !FabricLoader.getInstance().isModLoaded("ixeris");

	private static final long HWND_MESSAGE = -3L;
	private static final int WM_QUIT = 0x0012;
	private static final int WM_INPUT = 0x00FF;
	private static final int WM_APP_SYNC = 0x8001;

	private static final short HID_USAGE_PAGE_GENERIC = 0x01;
	private static final short HID_USAGE_GENERIC_MOUSE = 0x02;
	private static final int RIDEV_REMOVE = 0x00000001;
	private static final int RIDEV_INPUTSINK = 0x00000100;
	private static final int RAWINPUTDEVICE_SIZE_X64 = 16;
	private static final int RAW_BUFFER_BYTES = 8192;

	/** Atomic packed relative motion: high 32 bits = signed int dx, low 32 bits = signed int dy. */
	private static final AtomicLong PENDING_XY = new AtomicLong();
	/** Set while a reassert {@code WM_APP_SYNC} is queued; the input thread clears it on receipt. */
	private static final AtomicBoolean REASSERT_PENDING = new AtomicBoolean();
	/** Re-armed once per frame so GLFW cursor callbacks (up to the mouse polling rate) post at most one reassert. */
	private static boolean reassertArmed = true;

	private static WindowsLibrary user32Lib;
	private static long pRegisterRawInputDevices;
	private static long pGetRawInputBuffer;

	private static volatile boolean unavailable;
	private static volatile boolean sawAbsolutePointer;
	private static volatile boolean needsGlfwRestore;
	private static volatile boolean started;
	private static volatile boolean shutdownRequested;
	private static volatile boolean desiredRegistered;
	private static volatile boolean registered;
	private static volatile long msgHwnd;
	private static volatile long targetGen;
	private static volatile long appliedGen;
	private static volatile boolean loggedActivation;

	private Win32BufferedRawMouse() {}

	public static boolean isSupported() {
		return SUPPORTED && !unavailable && !sawAbsolutePointer;
	}

	public static boolean isActive() {
		return registered && desiredRegistered && !unavailable && !sawAbsolutePointer;
	}

	/** True once capture was requested, including while the input thread has not yet applied it. */
	public static boolean isRequested() {
		return desiredRegistered && isSupported();
	}

	/** Render thread, once per frame: allows the next {@link #reassertRegistrationAsync}. */
	public static void onFrame() {
		reassertArmed = true;
	}

	public static boolean consumeNeedsGlfwRestore() {
		if (needsGlfwRestore) {
			needsGlfwRestore = false;
			return true;
		}
		return false;
	}

	/** Atomically drains and returns packed {@code (dx, dy)} so diagonal mouse motion can never tear across frames. */
	public static long takePendingXY() {
		return PENDING_XY.getAndSet(0L);
	}

	public static int unpackDx(long packed) {
		return (int) (packed >> 32);
	}

	public static int unpackDy(long packed) {
		return (int) packed;
	}

	/** Atomically adds {@code (dx, dy)} into {@link #PENDING_XY} with int saturation. */
	static void addPendingXY(long dx, long dy) {
		while (true) {
			long prev = PENDING_XY.get();
			long nextDx = Math.clamp((long) (int) (prev >> 32) + dx, Integer.MIN_VALUE, Integer.MAX_VALUE);
			long nextDy = Math.clamp((long) (int) prev + dy, Integer.MIN_VALUE, Integer.MAX_VALUE);
			long next = (nextDx << 32) | (nextDy & 0xFFFFFFFFL);
			if (PENDING_XY.compareAndSet(prev, next)) {
				return;
			}
		}
	}

	/** Activates off-thread buffered raw mouse capture (must be called after GLFW grabs cursor). */
	public static void activate() {
		if (!isSupported() || !EphemeraCommon.config().windowsBufferedRawMouseInput) {
			return;
		}
		if (!ensureStarted()) {
			return;
		}
		if (desiredRegistered) {
			// Already requested; the input thread applies it asynchronously.
			return;
		}
		PENDING_XY.set(0L);
		requestSync(true);
	}

	/** Re-registers our message-only window asynchronously if GLFW reclaimed WM_INPUT after focus gain. */
	public static void reassertRegistrationAsync() {
		if (!isSupported() || !started || !desiredRegistered || !reassertArmed) {
			return;
		}
		long hwnd = msgHwnd;
		if (hwnd == 0L) {
			return;
		}
		reassertArmed = false;
		if (!REASSERT_PENDING.compareAndSet(false, true)) {
			return;
		}
		targetGen++;
		if (!User32.PostMessage(null, hwnd, WM_APP_SYNC, 1L, 0L)) {
			REASSERT_PENDING.set(false);
		}
	}

	/** Deactivates capture and unregisters RIDEV_REMOVE so GLFW handles desktop/menu cursor natively. */
	public static void deactivate() {
		PENDING_XY.set(0L);
		if (!started) {
			desiredRegistered = false;
			return;
		}
		requestSync(false);
		PENDING_XY.set(0L);
	}

	/** Applies live config toggle changes from the Ephemera settings screen. */
	public static void applySettingsLive(Minecraft mc) {
		if (!SUPPORTED || mc == null || mc.mouseHandler == null || mc.getWindow() == null) {
			return;
		}
		boolean rawOpt = RenderPlatform.isRawMouseInputEnabled(mc);
		if (EphemeraCommon.config().windowsBufferedRawMouseInput
			&& rawOpt
			&& mc.mouseHandler.isMouseGrabbed()
			&& mc.isWindowActive()) {
			activate();
		} else if (registered || desiredRegistered) {
			deactivate();
			RenderPlatform.updateRawMouseInput(mc, rawOpt);
		}
	}

	private static synchronized boolean ensureStarted() {
		if (started) {
			return msgHwnd != 0L && !unavailable;
		}
		if (!SUPPORTED || unavailable || shutdownRequested) {
			return false;
		}
		try {
			user32Lib = new WindowsLibrary("user32");
			pRegisterRawInputDevices = user32Lib.getFunctionAddress("RegisterRawInputDevices");
			pGetRawInputBuffer = user32Lib.getFunctionAddress("GetRawInputBuffer");
			if (pRegisterRawInputDevices == 0L || pGetRawInputBuffer == 0L) {
				unavailable = true;
				return false;
			}
		} catch (Throwable t) {
			LOGGER.debug("Win32 raw mouse API unavailable: {}", t.toString());
			unavailable = true;
			return false;
		}

		CountDownLatch ready = new CountDownLatch(1);
		Thread thread = new Thread(() -> runLoop(ready), "Ephemera-RawMouseInput");
		thread.setDaemon(true);
		thread.setPriority(Thread.MAX_PRIORITY);
		thread.start();
		try {
			if (!ready.await(1500L, TimeUnit.MILLISECONDS) || msgHwnd == 0L) {
				unavailable = true;
				// The thread may still be starting: make it exit and destroy its window once it gets there.
				shutdown();
				return false;
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			unavailable = true;
			shutdown();
			return false;
		}
		started = true;
		try {
			Runtime.getRuntime().addShutdownHook(new Thread(Win32BufferedRawMouse::shutdown, "Ephemera-RawMouseCleanup"));
		} catch (Throwable ignored) {
		}
		return true;
	}

	/** Posts the desired registration state to the input thread without waiting for it to apply. */
	private static void requestSync(boolean enable) {
		long hwnd = msgHwnd;
		desiredRegistered = enable;
		if (hwnd == 0L) {
			return;
		}
		targetGen++;
		User32.PostMessage(null, hwnd, WM_APP_SYNC, 0L, 0L);
	}

	private static void shutdown() {
		shutdownRequested = true;
		desiredRegistered = false;
		long hwnd = msgHwnd;
		if (hwnd != 0L) {
			User32.PostMessage(null, hwnd, WM_QUIT, 0L, 0L);
		}
	}

	private static void runLoop(CountDownLatch ready) {
		Win32DisplayRuntime.boostCurrentThreadHighQoS();
		long hwnd = 0L;
		ByteBuffer rawBuf = null;
		IntBuffer cbSizeBuf = null;
		ByteBuffer ridBuf = null;
		MSG msg = null;
		try {
			hwnd = User32.CreateWindowEx(
				null, 0, "STATIC", "EphemeraRawMouse", 0,
				0, 0, 0, 0, HWND_MESSAGE, 0L, 0L, 0L
			);
			if (hwnd == 0L) {
				unavailable = true;
				return;
			}
			rawBuf = MemoryUtil.memAlloc(RAW_BUFFER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
			cbSizeBuf = MemoryUtil.memAllocInt(1);
			ridBuf = MemoryUtil.memAlloc(RAWINPUTDEVICE_SIZE_X64).order(ByteOrder.LITTLE_ENDIAN);
			msg = MSG.calloc();

			long rawBufAddr = MemoryUtil.memAddress(rawBuf);
			long cbSizeAddr = MemoryUtil.memAddress(cbSizeBuf);
			long ridBufAddr = MemoryUtil.memAddress(ridBuf);
			Win32RawMouseParser.BatchResult batch = new Win32RawMouseParser.BatchResult();

			msgHwnd = hwnd;
			ready.countDown();

			while (!shutdownRequested) {
				boolean sawQuit = false;
				boolean forceReassert = false;
				// Drain thread + window messages below WM_INPUT (including WM_QUIT) without touching WM_INPUT.
				while (User32.PeekMessage(msg, 0L, 0, WM_INPUT - 1, User32.PM_REMOVE)) {
					int m = msg.message();
					if (m == WM_QUIT) {
						sawQuit = true;
						break;
					}
					if (msg.hwnd() != 0L) {
						User32.DefWindowProc(msg.hwnd(), m, msg.wParam(), msg.lParam());
					}
				}
				// Drain thread + window messages above WM_INPUT (including WM_APP_SYNC) without touching WM_INPUT.
				while (!sawQuit && User32.PeekMessage(msg, 0L, WM_INPUT + 1, 0xFFFF, User32.PM_REMOVE)) {
					int m = msg.message();
					if (m == WM_APP_SYNC) {
						if (msg.wParam() != 0L) {
							forceReassert = true;
							REASSERT_PENDING.set(false);
						}
					} else if (msg.hwnd() != 0L) {
						User32.DefWindowProc(msg.hwnd(), m, msg.wParam(), msg.lParam());
					}
				}
				if (sawQuit || shutdownRequested) {
					break;
				}
				if (forceReassert || desiredRegistered != registered || appliedGen < targetGen) {
					applyRegistration(hwnd, ridBuf, ridBufAddr, desiredRegistered);
				}
				if (registered) {
					drainRawInputBuffer(hwnd, rawBuf, rawBufAddr, cbSizeBuf, cbSizeAddr, ridBuf, ridBufAddr, batch);
				} else {
					// Discard any stale WM_INPUT messages left in the queue right as we unregistered;
					// leaving even one unread WM_INPUT causes WaitMessage() to return immediately in a
					// tight 100% CPU spin loop while in menus or unfocused.
					while (User32.PeekMessage(msg, 0L, WM_INPUT, WM_INPUT, User32.PM_REMOVE)) {
						// discarded
					}
					cbSizeBuf.put(0, RAW_BUFFER_BYTES);
					JNI.invokePPI(rawBufAddr, cbSizeAddr, Win32RawMouseParser.HEADER_SIZE_X64, pGetRawInputBuffer);
				}
				if (shutdownRequested) {
					break;
				}
				User32.WaitMessage(null);
			}
		} catch (Throwable t) {
			LOGGER.warn("Win32 buffered raw mouse input thread stopped; falling back to vanilla GLFW: {}", t.toString());
			unavailable = true;
			needsGlfwRestore = true;
		} finally {
			ready.countDown();
			if (registered && ridBuf != null) {
				try {
					registerDevice(ridBuf, MemoryUtil.memAddress(ridBuf), false, 0L);
				} catch (Throwable ignored) {
				}
				registered = false;
			}
			msgHwnd = 0L;
			if (hwnd != 0L) {
				try {
					User32.DestroyWindow(null, hwnd);
				} catch (Throwable ignored) {
				}
			}
			if (msg != null) msg.free();
			if (ridBuf != null) MemoryUtil.memFree(ridBuf);
			if (cbSizeBuf != null) MemoryUtil.memFree(cbSizeBuf);
			if (rawBuf != null) MemoryUtil.memFree(rawBuf);
		}
	}

	private static void applyRegistration(long hwnd, ByteBuffer ridBuf, long ridBufAddr, boolean enable) {
		long seenGen = targetGen;
		if (enable && !sawAbsolutePointer && !unavailable) {
			if (registerDevice(ridBuf, ridBufAddr, true, hwnd)) {
				registered = true;
				if (!loggedActivation) {
					loggedActivation = true;
					LOGGER.info("Enabled dedicated off-thread Win32 buffered raw mouse input (GetRawInputBuffer)");
				}
			} else {
				registered = false;
				unavailable = true;
				needsGlfwRestore = true;
			}
		} else {
			if (registered) {
				registerDevice(ridBuf, ridBufAddr, false, 0L);
				registered = false;
			}
		}
		appliedGen = seenGen;
	}

	private static void drainRawInputBuffer(long hwnd, ByteBuffer rawBuf, long rawBufAddr,
											IntBuffer cbSizeBuf, long cbSizeAddr,
											ByteBuffer ridBuf, long ridBufAddr,
											Win32RawMouseParser.BatchResult batch) {
		for (int pass = 0; pass < 16; pass++) {
			cbSizeBuf.put(0, RAW_BUFFER_BYTES);
			int count = JNI.invokePPI(rawBufAddr, cbSizeAddr, Win32RawMouseParser.HEADER_SIZE_X64, pGetRawInputBuffer);
			if (count == 0) {
				break;
			}
			if (count < 0) {
				// ERROR_INSUFFICIENT_BUFFER or unexpected error: drain queued WM_INPUT so WaitMessage
				// cannot spin at 100% CPU, and stop this batch cleanly.
				MSG discard = MSG.create(rawBufAddr);
				for (int d = 0; d < 64 && User32.PeekMessage(discard, hwnd, WM_INPUT, WM_INPUT, User32.PM_REMOVE); d++) {
				}
				break;
			}
			int bytesRead = cbSizeBuf.get(0);
			int limit = (bytesRead > 0 && bytesRead <= RAW_BUFFER_BYTES) ? bytesRead : RAW_BUFFER_BYTES;
			Win32RawMouseParser.parseBuffer(rawBuf, limit, count, batch);
			if (batch.sawAbsolute) {
				LOGGER.info("Detected absolute pointer input (tablet/remote desktop); reverting to vanilla mouse input");
				sawAbsolutePointer = true;
				desiredRegistered = false;
				applyRegistration(hwnd, ridBuf, ridBufAddr, false);
				needsGlfwRestore = true;
				PENDING_XY.set(0L);
				return;
			}
			if (registered && desiredRegistered && (batch.dx != 0L || batch.dy != 0L)) {
				addPendingXY(batch.dx, batch.dy);
			}
		}
	}

	private static boolean registerDevice(ByteBuffer ridBuf, long ridBufAddr, boolean enable, long targetHwnd) {
		ridBuf.putShort(0, HID_USAGE_PAGE_GENERIC);
		ridBuf.putShort(2, HID_USAGE_GENERIC_MOUSE);
		ridBuf.putInt(4, enable ? RIDEV_INPUTSINK : RIDEV_REMOVE);
		ridBuf.putLong(8, enable ? targetHwnd : 0L);
		return JNI.invokePI(ridBufAddr, 1, RAWINPUTDEVICE_SIZE_X64, pRegisterRawInputDevices) != 0;
	}
}
