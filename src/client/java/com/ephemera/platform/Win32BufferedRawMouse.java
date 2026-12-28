package com.ephemera.platform;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.diagnostics.InputTiming;
import com.ephemera.core.platform.RawMouseResampler;
import com.ephemera.core.platform.Win32RawMouseParser;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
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
 * Dedicated Windows off-thread raw mouse input reader using {@code GetRawInputBuffer} on a private
 * {@code HWND_MESSAGE} window (normal priority on HighQoS P-cores by default so it never preempts
 * the render thread).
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
			&& !isIxerisLoaded();

	private static boolean isIxerisLoaded() {
		try {
			return FabricLoader.getInstance().isModLoaded("ixeris");
		} catch (Throwable ignored) {
			return false;
		}
	}

	private static final long HWND_MESSAGE = -3L;
	private static final int WM_QUIT = 0x0012;
	private static final int WM_INPUT = 0x00FF;
	private static final int WM_APP_SYNC = 0x8001;
	private static final boolean DIAG = Boolean.getBoolean("ephemera.diag.rawMouse");
	private static final boolean RAW_WORKER_HIGH_PRIO = Boolean.getBoolean("ephemera.win32.rawWorkerHighPrio");
	private static final long RAW_DRAIN_COOLDOWN_NS =
		Math.max(0L, Math.min(1000L, Long.getLong("ephemera.win32.rawDrainCooldownUs", 0L))) * 1_000L;

	private static final short HID_USAGE_PAGE_GENERIC = 0x01;
	private static final short HID_USAGE_GENERIC_MOUSE = 0x02;
	private static final int RIDEV_REMOVE = 0x00000001;
	private static final int RIDEV_INPUTSINK = 0x00000100;
	private static final int RID_INPUT = 0x10000003;
	private static final int RAWINPUTDEVICE_SIZE_X64 = 16;
	private static final int RAW_BUFFER_BYTES = 8192;

	/** Atomic packed relative motion: high 32 bits = signed int dx, low 32 bits = signed int dy. */
	private static final AtomicLong PENDING_XY = new AtomicLong();
	private static final Motion MOTION = new Motion();
	private static volatile BatchTiming timing;

	// One monitor per diagnostics session. An old reader cannot stamp a new session.
	private static final class BatchTiming {
		long latestNs;
		long deferredNs;
	}

	/** Render-thread view. Valid only until the next sample. */
	public static final class Motion {
		private double dx, dy;

		private Motion() {}

		public double dx() { return dx; }
		public double dy() { return dy; }
	}

	// One instance per grab so a late packet can never leak a fraction into the next session.
	private static volatile RawMouseResampler resampler;
	/** Monotonic sync generation bumped by activate, deactivate, and reassert requests. */
	private static final AtomicLong TARGET_GEN = new AtomicLong();
	/** Set while a reassert {@code WM_APP_SYNC} is queued; the input thread clears it on receipt. */
	private static final AtomicBoolean REASSERT_PENDING = new AtomicBoolean();
	/** Set before posting WM_APP_SYNC or WM_QUIT so the input loop never skips control-message drains. */
	private static final AtomicBoolean CONTROL_MSG_PENDING = new AtomicBoolean();
	/** Optional wake/report telemetry (enabled only with -Dephemera.diag.rawMouse=true). */
	private static long diagWakes;
	private static long diagEmptyWakes;
	private static long diagRawCalls;
	private static long diagReports;
	private static long diagReasserts;
	private static long diagMaxDrainNs;
	private static long diagLastReportNs;
	/** Coordinates bounded deactivate handoff so RIDEV_REMOVE finishes before GLFW re-configures cursor mode. */
	private static final Object SYNC_LOCK = new Object();
	/** Maximum time deactivate() waits for the off-thread input worker to finish RIDEV_REMOVE (~10-50 us typical). */
	private static final long DEACTIVATE_SYNC_TIMEOUT_NS = 5_000_000L;
	/** Re-armed once per frame so GLFW cursor callbacks (up to the mouse polling rate) post at most one reassert. */
	private static boolean reassertArmed = true;

	private static WindowsLibrary user32Lib;
	private static long pRegisterRawInputDevices;
	private static long pGetRawInputBuffer;
	private static long pGetRawInputData;

	private static volatile boolean unavailable;
	private static volatile boolean sawAbsolutePointer;
	private static volatile boolean needsGlfwRestore;
	private static volatile long pendingRestoreGen;
	private static volatile boolean started;
	private static volatile boolean shutdownRequested;
	private static volatile boolean desiredRegistered;
	private static volatile boolean registered;
	private static volatile long msgHwnd;
	private static volatile long activationGen;
	private static volatile long appliedGen;
	private static volatile boolean loggedActivation;

	private Win32BufferedRawMouse() {}

	public static boolean isSupported() {
		return SUPPORTED && !unavailable && !sawAbsolutePointer;
	}

	public static boolean isActive() {
		return registered && desiredRegistered && !unavailable && !sawAbsolutePointer
			&& appliedGen >= activationGen;
	}

	/** True once capture was requested, including while the input thread has not yet applied it. */
	public static boolean isRequested() {
		return desiredRegistered && isSupported();
	}

	/** True when the background worker currently holds Win32 raw-input registration. */
	public static boolean isRegistered() {
		return registered;
	}

	/** Render thread, once per frame: allows the next {@link #reassertRegistrationAsync}. */
	public static void onFrame() {
		reassertArmed = true;
	}

	public static void markDeferred() {
		BatchTiming session = timing;
		if (session != null) session.deferredNs = System.nanoTime();
	}

	private static void stopTiming() {
		timing = null;
	}

	public static boolean consumeNeedsGlfwRestore() {
		if (needsGlfwRestore) {
			needsGlfwRestore = false;
			return true;
		}
		return false;
	}

	/**
	 * Centralized GLFW raw-input restoration: waits until the background worker has confirmed
	 * {@code RIDEV_REMOVE} for {@code pendingRestoreGen}, then forces GLFW past its internal
	 * {@code rawMouseMotion == value} no-op by toggling {@code false -> true} when raw mode is
	 * enabled on a grabbed, active window. Returns {@code true} iff GLFW was restored now (so the
	 * caller should set {@code ignoreFirstMove = true}).
	 */
	public static boolean tryCompletePendingGlfwRestore(
		java.util.function.Consumer<Boolean> applyRawMode,
		boolean rawOpt,
		boolean grabbed,
		boolean windowActive
	) {
		if (!needsGlfwRestore) {
			return false;
		}
		// If capture was re-activated (rapid release->grab), Ephemera owns raw input again.
		if (desiredRegistered && !unavailable && !sawAbsolutePointer && !shutdownRequested) {
			needsGlfwRestore = false;
			pendingRestoreGen = 0L;
			return false;
		}
		long reqGen = pendingRestoreGen;
		if (registered || (started && !unavailable && !shutdownRequested && reqGen > 0L && appliedGen < reqGen)) {
			// Worker RIDEV_REMOVE still in flight; retry on the next frame so a late removal
			// can never wipe out a freshly restored GLFW raw-input registration.
			return false;
		}
		needsGlfwRestore = false;
		pendingRestoreGen = 0L;
		restoreGlfwRawModeNow(applyRawMode, rawOpt, grabbed, windowActive);
		return true;
	}

	/**
	 * Deactivates Ephemera's raw-input worker and restores GLFW raw mouse registration once
	 * {@code RIDEV_REMOVE} is confirmed (immediately if the bounded wait completes, or deferred to
	 * {@link #tryCompletePendingGlfwRestore} on timeout). Returns {@code true} if GLFW was restored now.
	 */
	public static boolean deactivateAndRestoreGlfw(
		java.util.function.Consumer<Boolean> applyRawMode,
		boolean rawOpt,
		boolean grabbed,
		boolean windowActive
	) {
		long gen = deactivateAndReturnGen();
		needsGlfwRestore = true;
		pendingRestoreGen = gen;
		return tryCompletePendingGlfwRestore(applyRawMode, rawOpt, grabbed, windowActive);
	}

	private static void restoreGlfwRawModeNow(
		java.util.function.Consumer<Boolean> applyRawMode,
		boolean rawOpt,
		boolean grabbed,
		boolean windowActive
	) {
		if (rawOpt && grabbed && windowActive) {
			// GLFW skips RegisterRawInputDevices when rawMouseMotion already equals true; cycling
			// through false forces GLFW to re-register its HWND with Windows.
			applyRawMode.accept(false);
			applyRawMode.accept(true);
		} else {
			applyRawMode.accept(rawOpt);
		}
	}

	/** Atomically drains and returns packed {@code (dx, dy)} so diagonal mouse motion can never tear across frames. */
	static long takePendingXY() {
		// Avoid an atomic write on idle frames. A packet arriving after an empty read
		// remains queued for the next frame, just as it would after an empty exchange.
		return PENDING_XY.get() == 0L ? 0L : PENDING_XY.getAndSet(0L);
	}

	public static int unpackDx(long packed) {
		return (int) (packed >> 32);
	}

	public static int unpackDy(long packed) {
		return (int) packed;
	}

	/** The default direct path takes no lock and reads no extra clock. */
	public static Motion sampleMotion(InputTiming probe) {
		RawMouseResampler active = resampler;
		return sampleMotion(probe, active, active == null ? 0 : EphemeraPacerRuntime.mouseFrameDeadlineNs());
	}

	static Motion sampleMotion(InputTiming probe, RawMouseResampler active, long deadlineNs) {
		BatchTiming session = timing;
		if (probe == null) {
			if (session != null) stopTiming();
			return drain(active, deadlineNs, active == null ? 0 : System.nanoTime());
		}
		if (session == null) timing = session = new BatchTiming();
		long batch, now;
		Motion result;
		synchronized (session) {
			now = System.nanoTime();
			result = drain(active, deadlineNs, now);
			batch = session.latestNs;
			session.latestNs = 0;
		}
		if (batch != 0) probe.motion(batch, now, session.deferredNs != 0 && batch >= session.deferredNs);
		session.deferredNs = 0;
		return result;
	}

	private static Motion drain(RawMouseResampler active, long deadlineNs, long now) {
		if (active != null) {
			active.sample(now, deadlineNs);
			MOTION.dx = active.dx();
			MOTION.dy = active.dy();
		} else {
			long packed = takePendingXY();
			MOTION.dx = unpackDx(packed);
			MOTION.dy = unpackDy(packed);
		}
		return MOTION;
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
		stopTiming();
		resampler = EphemeraCommon.config().windowsMouseResampling ? new RawMouseResampler() : null;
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
		TARGET_GEN.incrementAndGet();
		CONTROL_MSG_PENDING.set(true);
		if (!User32.PostMessage(null, hwnd, WM_APP_SYNC, 1L, 0L)) {
			REASSERT_PENDING.set(false);
		}
	}

	/**
	 * Deactivates capture asynchronously without blocking the render thread. Safe on GUI open
	 * ({@code MouseHandler.releaseMouse}), where GLFW switches to normal cursor mode rather than
	 * claiming {@code WM_INPUT}; {@code desiredRegistered = false} immediately stops delta consumption
	 * and the off-thread input worker applies {@code RIDEV_REMOVE} in FIFO generation order.
	 */
	public static void deactivateAsync() {
		stopTiming();
		resampler = null;
		PENDING_XY.set(0L);
		if (!started) {
			desiredRegistered = false;
			return;
		}
		if (desiredRegistered || registered) {
			requestSync(false);
		}
		PENDING_XY.set(0L);
	}

	/**
	 * Deactivates capture and waits briefly for {@code RIDEV_REMOVE} to finish on the input thread
	 * so a subsequent GLFW {@code grabMouse()} / {@code updateRawMouseInput()} can never race with
	 * an out-of-order {@code RIDEV_REMOVE} or observe a stale {@code registered == true}.
	 */
	public static void deactivate() {
		deactivateAndReturnGen();
	}

	private static long deactivateAndReturnGen() {
		stopTiming();
		resampler = null;
		PENDING_XY.set(0L);
		if (!started) {
			desiredRegistered = false;
			return 0L;
		}
		long gen = requestSync(false);
		if (gen > 0L) {
			awaitApplied(gen, DEACTIVATE_SYNC_TIMEOUT_NS);
		}
		PENDING_XY.set(0L);
		return gen;
	}

	/** Applies live config toggle changes from the Ephemera settings screen. */
	public static void applySettingsLive(Minecraft mc) {
		if (!SUPPORTED || mc == null || mc.mouseHandler == null || mc.getWindow() == null) {
			return;
		}
		PollingRateService.onLifecycleTransition();
		Win32DisplayRuntime.forceNextPollEvents();
		RenderPlatform.forceVanillaNextPoll();
		boolean rawOpt = RenderPlatform.isRawMouseInputEnabled(mc);
		boolean grabbed = mc.mouseHandler.isMouseGrabbed();
		boolean active = mc.isWindowActive();
		boolean wantBuffered = EphemeraCommon.config().windowsBufferedRawMouseInput;
		LOGGER.info("Applied Windows Off-Thread Raw Mouse setting live: enabled={} (rawInput={}, grabbed={}, active={})",
			wantBuffered, rawOpt, grabbed, active);
		if (wantBuffered
			&& rawOpt
			&& grabbed
			&& active) {
			activate();
		} else if (registered || desiredRegistered) {
			deactivateAndRestoreGlfw(enabled -> RenderPlatform.updateRawMouseInput(mc, enabled), rawOpt, grabbed, active);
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
			pGetRawInputData = user32Lib.getFunctionAddress("GetRawInputData");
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
		thread.setPriority(RAW_WORKER_HIGH_PRIO ? Thread.MAX_PRIORITY : Thread.NORM_PRIORITY);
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

	/**
	 * Posts the desired registration state to the input thread and returns its monotonic generation
	 * (or {@code 0L} if no message window is alive to receive it).
	 */
	private static long requestSync(boolean enable) {
		long hwnd = msgHwnd;
		long gen;
		synchronized (SYNC_LOCK) {
			if (enable && (unavailable || sawAbsolutePointer)) {
				desiredRegistered = false;
				return 0L;
			}
			gen = TARGET_GEN.incrementAndGet();
			if (enable) {
				// Gate isActive() on this activation generation before flipping desiredRegistered so
				// a rapid release->grab can never misreport active while GLFW still owns WM_INPUT.
				activationGen = gen;
			}
			desiredRegistered = enable;
		}
		if (hwnd == 0L) {
			return 0L;
		}
		CONTROL_MSG_PENDING.set(true);
		return User32.PostMessage(null, hwnd, WM_APP_SYNC, 0L, 0L) ? gen : 0L;
	}

	private static void awaitApplied(long gen, long timeoutNs) {
		if (appliedGen >= gen || msgHwnd == 0L || shutdownRequested || unavailable) {
			return;
		}
		long deadline = System.nanoTime() + timeoutNs;
		synchronized (SYNC_LOCK) {
			while (appliedGen < gen && msgHwnd != 0L && !shutdownRequested && !unavailable) {
				long remainingNs = deadline - System.nanoTime();
				if (remainingNs <= 0L) {
					break;
				}
				try {
					long ms = remainingNs / 1_000_000L;
					int ns = (int) (remainingNs % 1_000_000L);
					SYNC_LOCK.wait(ms, ns);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				}
			}
		}
	}

	private static void shutdown() {
		shutdownRequested = true;
		desiredRegistered = false;
		CONTROL_MSG_PENDING.set(true);
		long hwnd = msgHwnd;
		if (hwnd != 0L) {
			User32.PostMessage(null, hwnd, WM_QUIT, 0L, 0L);
		}
	}

	private static void runLoop(CountDownLatch ready) {
		if (RAW_WORKER_HIGH_PRIO) {
			Win32DisplayRuntime.boostCurrentThreadHighQoS();
		} else {
			Win32DisplayRuntime.boostCurrentThreadNormalPrioHighQoS();
		}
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

			int emptyPeekStreak = 0;
			while (!shutdownRequested) {
				boolean sawQuit = false;
				boolean forceReassert = false;
				CONTROL_MSG_PENDING.set(false);
				// Drain thread + window messages below WM_INPUT (including WM_QUIT) without touching WM_INPUT.
				// Empty filtered PeekMessage takes ~12 ns in user mode (no win32k USER lock), unlike GetQueueStatus.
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
				// Drain thread + window messages above WM_INPUT (including WM_APP_SYNC and WM_QUIT) without touching WM_INPUT.
				while (!sawQuit && User32.PeekMessage(msg, 0L, WM_INPUT + 1, 0xFFFF, User32.PM_REMOVE)) {
					int m = msg.message();
					if (m == WM_QUIT) {
						sawQuit = true;
						break;
					}
					if (m == WM_APP_SYNC) {
						if (msg.wParam() != 0L) {
							forceReassert = true;
							REASSERT_PENDING.set(false);
							if (DIAG) diagReasserts++;
						}
					} else if (msg.hwnd() != 0L) {
						User32.DefWindowProc(msg.hwnd(), m, msg.wParam(), msg.lParam());
					}
				}
				if (sawQuit || shutdownRequested) {
					break;
				}
				if (forceReassert || hasPendingRegistrationChange() || appliedGen < TARGET_GEN.get()) {
					long curTargetGen;
					boolean want;
					synchronized (SYNC_LOCK) {
						curTargetGen = TARGET_GEN.get();
						want = desiredRegistered;
					}
					applyRegistration(hwnd, ridBuf, ridBufAddr, want, curTargetGen);
				}
				int reportsRead = 0;
				if (registered) {
					long drainT0 = DIAG ? System.nanoTime() : 0L;
					reportsRead = drainRawInputBuffer(hwnd, rawBuf, rawBufAddr, cbSizeBuf, cbSizeAddr, ridBuf, ridBufAddr, batch);
					if (DIAG) {
						long drainDur = System.nanoTime() - drainT0;
						if (drainDur > diagMaxDrainNs) diagMaxDrainNs = drainDur;
						diagWakes++;
						if (reportsRead == 0) diagEmptyWakes++;
						diagReports += reportsRead;
						long now = System.nanoTime();
						if (diagLastReportNs == 0L) {
							diagLastReportNs = now;
						} else if (now - diagLastReportNs >= 2_000_000_000L) {
							double sec = (now - diagLastReportNs) / 1e9;
							LOGGER.info("RawMouseDiag: wakes={}/s empty={}/s rawCalls={}/s reports={}/s maxDrain={}us reasserts={}",
								Math.round(diagWakes / sec), Math.round(diagEmptyWakes / sec),
								Math.round(diagRawCalls / sec), Math.round(diagReports / sec),
								diagMaxDrainNs / 1_000L, diagReasserts);
							diagWakes = diagEmptyWakes = diagRawCalls = diagReports = diagReasserts = diagMaxDrainNs = 0L;
							diagLastReportNs = now;
						}
					}
				} else {
					emptyPeekStreak = 0;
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
				if (registered) {
					if (RAW_DRAIN_COOLDOWN_NS > 0L && reportsRead > 0) {
						Win32DisplayRuntime.parkNanos(RAW_DRAIN_COOLDOWN_NS);
					}
					// GetRawInputBuffer drains raw-input payloads WITHOUT clearing the thread's
					// QS_RAWINPUT wake flag, which caused WaitMessage() to spin at ~1M wakes/s and
					// contend on win32k's global USER lock. A filtered PM_NOREMOVE peek clears
					// QS_RAWINPUT (same technique as SDL3); if a packet arrived in the meantime,
					// loop immediately without sleeping.
					if (User32.PeekMessage(msg, 0L, WM_INPUT, WM_INPUT, User32.PM_NOREMOVE)) {
						if (reportsRead > 0) {
							emptyPeekStreak = 0;
							continue;
						}
						if (++emptyPeekStreak < 3) {
							continue;
						}
						// Safety valve against any undrainable stale WM_INPUT message: remove and decode it via
						// GetRawInputData before continuing so a real mouse packet is never silently dropped.
						if (User32.PeekMessage(msg, 0L, WM_INPUT, WM_INPUT, User32.PM_REMOVE)) {
							long lParam = msg.lParam();
							if (pGetRawInputData != 0L && lParam != 0L) {
								cbSizeBuf.put(0, RAW_BUFFER_BYTES);
								int bytes = JNI.invokePPPI(lParam, RID_INPUT, rawBufAddr, cbSizeAddr,
									Win32RawMouseParser.HEADER_SIZE_X64, pGetRawInputData);
								if (bytes >= Win32RawMouseParser.MIN_MOUSE_RECORD_SIZE_X64 && bytes <= RAW_BUFFER_BYTES) {
									RawMouseResampler active = resampler;
									Win32RawMouseParser.parseBuffer(rawBuf, bytes, 1, batch, active != null);
									if (batch.sawAbsolute) {
										handleAbsolutePointer(hwnd, ridBuf, ridBufAddr);
									} else if (registered && desiredRegistered && appliedGen >= activationGen) {
										if (batch.mousePackets > 0) {
											PollingRateService.recordBufferedPackets(batch.mousePackets);
										}
										deliverMotion(batch, active);
									}
								}
							}
							if (msg.hwnd() != 0L) {
								User32.DefWindowProc(msg.hwnd(), WM_INPUT, msg.wParam(), msg.lParam());
							}
						}
						emptyPeekStreak = 0;
						continue;
					}
					emptyPeekStreak = 0;
				}
				// Re-check control state AFTER the WM_INPUT peek so a concurrent PostMessage never sleeps.
				if (shouldSkipWaitMessage()) {
					continue;
				}
				User32.WaitMessage(null);
			}
		} catch (Throwable t) {
			LOGGER.warn("Win32 buffered raw mouse input thread stopped; falling back to vanilla GLFW: {}", t.toString());
			synchronized (SYNC_LOCK) {
				unavailable = true;
				desiredRegistered = false;
				pendingRestoreGen = 0L;
				needsGlfwRestore = true;
				SYNC_LOCK.notifyAll();
			}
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
			synchronized (SYNC_LOCK) {
				SYNC_LOCK.notifyAll();
			}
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

	static boolean hasPendingRegistrationChange() {
		boolean effectiveDesired = desiredRegistered && !unavailable && !sawAbsolutePointer;
		return effectiveDesired != registered;
	}

	static boolean shouldSkipWaitMessage() {
		return CONTROL_MSG_PENDING.get() || hasPendingRegistrationChange() || appliedGen < TARGET_GEN.get();
	}

	private static void handleAbsolutePointer(long hwnd, ByteBuffer ridBuf, long ridBufAddr) {
		LOGGER.info("Detected absolute pointer input (tablet/remote desktop); reverting to vanilla mouse input");
		sawAbsolutePointer = true;
		desiredRegistered = false;
		applyRegistration(hwnd, ridBuf, ridBufAddr, false, TARGET_GEN.get());
		pendingRestoreGen = 0L;
		needsGlfwRestore = true;
		PENDING_XY.set(0L);
	}

	private static void applyRegistration(long hwnd, ByteBuffer ridBuf, long ridBufAddr, boolean enable, long seenGen) {
		applyRegistrationAction(
			enable,
			seenGen,
			() -> registerDevice(ridBuf, ridBufAddr, true, hwnd),
			() -> registerDevice(ridBuf, ridBufAddr, false, 0L)
		);
	}

	static void applyRegistrationAction(
		boolean enable,
		long seenGen,
		java.util.function.BooleanSupplier registerEnableFn,
		Runnable registerDisableFn
	) {
		boolean wasRegistered = registered;
		if (enable && !sawAbsolutePointer && !unavailable) {
			if (registerEnableFn.getAsBoolean()) {
				if (!wasRegistered) {
					PENDING_XY.set(0L);
				}
				registered = true;
				if (!loggedActivation) {
					loggedActivation = true;
					LOGGER.info("Enabled dedicated off-thread Win32 buffered raw mouse input (GetRawInputBuffer)");
				}
			} else {
				LOGGER.warn("Win32 RegisterRawInputDevices failed; falling back to vanilla GLFW raw input");
				synchronized (SYNC_LOCK) {
					registered = false;
					unavailable = true;
					desiredRegistered = false;
					pendingRestoreGen = 0L;
					needsGlfwRestore = true;
					if (seenGen > appliedGen) {
						appliedGen = seenGen;
					}
					SYNC_LOCK.notifyAll();
				}
				PENDING_XY.set(0L);
				return;
			}
		} else {
			if (registered) {
				registerDisableFn.run();
				registered = false;
			}
			if (unavailable || sawAbsolutePointer) {
				desiredRegistered = false;
			}
			PENDING_XY.set(0L);
		}
		synchronized (SYNC_LOCK) {
			if (seenGen > appliedGen) {
				appliedGen = seenGen;
			}
			SYNC_LOCK.notifyAll();
		}
	}

	private static int drainRawInputBuffer(long hwnd, ByteBuffer rawBuf, long rawBufAddr,
											IntBuffer cbSizeBuf, long cbSizeAddr,
											ByteBuffer ridBuf, long ridBufAddr,
											Win32RawMouseParser.BatchResult batch) {
		int totalReports = 0;
		for (int pass = 0; pass < 16; pass++) {
			cbSizeBuf.put(0, RAW_BUFFER_BYTES);
			if (DIAG) diagRawCalls++;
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
			totalReports += count;
			int bytesRead = cbSizeBuf.get(0);
			int limit = (bytesRead > 0 && bytesRead <= RAW_BUFFER_BYTES) ? bytesRead : RAW_BUFFER_BYTES;
			RawMouseResampler active = resampler;
			Win32RawMouseParser.parseBuffer(rawBuf, limit, count, batch, active != null);
			if (batch.sawAbsolute) {
				handleAbsolutePointer(hwnd, ridBuf, ridBufAddr);
				return totalReports;
			}
			if (registered && desiredRegistered && appliedGen >= activationGen) {
				if (batch.mousePackets > 0) {
					PollingRateService.recordBufferedPackets(batch.mousePackets);
				}
				deliverMotion(batch, active);
			}
			if (count < 64) {
				// Normal wake (buffer holds ~170 x64 mouse records in 8192 bytes, and GetRawInputBuffer
				// leaves *pcbSize unchanged on success): avoid a guaranteed-empty second syscall.
				// The caller's PM_NOREMOVE peek loops immediately if another packet arrived.
				break;
			}
		}
		return totalReports;
	}

	static void deliverMotion(Win32RawMouseParser.BatchResult batch, RawMouseResampler active) {
		if (!batch.hasMotion()) return;
		BatchTiming session = timing;
		if (session == null) {
			if (active != null) active.add(batch, System.nanoTime());
			else addPendingXY(batch.dx, batch.dy);
			return;
		}
		long deliveredNs = System.nanoTime();
		synchronized (session) {
			session.latestNs = deliveredNs;
			if (active != null) active.add(batch, deliveredNs);
			else addPendingXY(batch.dx, batch.dy);
		}
	}

	private static boolean registerDevice(ByteBuffer ridBuf, long ridBufAddr, boolean enable, long targetHwnd) {
		ridBuf.putShort(0, HID_USAGE_PAGE_GENERIC);
		ridBuf.putShort(2, HID_USAGE_GENERIC_MOUSE);
		ridBuf.putInt(4, enable ? RIDEV_INPUTSINK : RIDEV_REMOVE);
		ridBuf.putLong(8, enable ? targetHwnd : 0L);
		return JNI.invokePI(ridBufAddr, 1, RAWINPUTDEVICE_SIZE_X64, pRegisterRawInputDevices) != 0;
	}

	/** Package-private test seams for verifying registration generation & handoff invariants without Win32 hooks. */
	static void resetStateForTest() {
		synchronized (SYNC_LOCK) {
			stopTiming();
			resampler = null;
			PENDING_XY.set(0L);
			TARGET_GEN.set(0L);
			REASSERT_PENDING.set(false);
			CONTROL_MSG_PENDING.set(false);
			reassertArmed = true;
			unavailable = false;
			sawAbsolutePointer = false;
			needsGlfwRestore = false;
			pendingRestoreGen = 0L;
			started = false;
			shutdownRequested = false;
			desiredRegistered = false;
			registered = false;
			msgHwnd = 0L;
			activationGen = 0L;
			appliedGen = 0L;
			SYNC_LOCK.notifyAll();
		}
	}

	static long beginSyncStateForTest(boolean enable, boolean keepRegistered, long fakeHwnd) {
		synchronized (SYNC_LOCK) {
			msgHwnd = fakeHwnd;
			registered = keepRegistered;
			long gen = TARGET_GEN.incrementAndGet();
			if (enable) {
				activationGen = gen;
			}
			desiredRegistered = enable;
			return gen;
		}
	}

	static long bumpReassertGenForTest() {
		return TARGET_GEN.incrementAndGet();
	}

	static void completeAppliedForTest(boolean nowRegistered, long seenGen) {
		synchronized (SYNC_LOCK) {
			registered = nowRegistered;
			if (seenGen > appliedGen) {
				appliedGen = seenGen;
			}
			SYNC_LOCK.notifyAll();
		}
	}

	static void awaitAppliedForTest(long gen, long timeoutNs) {
		awaitApplied(gen, timeoutNs);
	}

	static void armPendingGlfwRestoreForTest(long gen, boolean isStarted, boolean isRegistered, boolean isDesired) {
		synchronized (SYNC_LOCK) {
			started = isStarted;
			registered = isRegistered;
			desiredRegistered = isDesired;
			pendingRestoreGen = gen;
			needsGlfwRestore = true;
		}
	}

	static long requestSyncForTest(boolean enable) {
		return requestSync(enable);
	}

	static void markUnavailableForTest(boolean isSawAbsolute) {
		synchronized (SYNC_LOCK) {
			if (isSawAbsolute) sawAbsolutePointer = true;
			else unavailable = true;
			registered = false;
			desiredRegistered = false;
			pendingRestoreGen = 0L;
			needsGlfwRestore = true;
		}
	}
}
