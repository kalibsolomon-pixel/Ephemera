package com.ephemera.platform;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.pacing.EphemeraFramePacer;
import net.minecraft.util.Util;
import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.windows.User32;
import org.lwjgl.system.windows.WindowsLibrary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Windows scheduling and presentation tweaks for borderless fullscreen and capture, through
 * LWJGL's Win32 bindings. Every call fails soft on older Windows builds and is a no-op elsewhere.
 * <ul>
 *   <li>1 ms timer resolution ({@code timeBeginPeriod}) and high-resolution waitable timer, so
 *       frame pacer parks wake on time.</li>
 *   <li>Power Throttling / EcoQoS opt-out (restored to OS defaults when disabled), so Windows 11
 *       does not slow the game or ignore its timer resolution while another window (OBS, Discord)
 *       has focus.</li>
 *   <li>DWM corner and border attributes that keep borderless fullscreen eligible for
 *       Independent Flip.</li>
 * </ul>
 */
public final class Win32DisplayRuntime {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/Win32Display");
	public static final boolean IS_WINDOWS = Util.getPlatform() == Util.OS.WINDOWS;

	// DWM window attributes (Windows 11 22000+, safely ignored with HRESULT error on Windows 10)
	private static final int DWMWA_WINDOW_CORNER_PREFERENCE = 33;
	private static final int DWMWA_BORDER_COLOR = 34;
	private static final int DWMWCP_DEFAULT = 0;
	private static final int DWMWCP_DONOTROUND = 1;
	private static final int DWMWA_COLOR_NONE = 0xFFFFFFFE;
	private static final int DWMWA_COLOR_DEFAULT = 0xFFFFFFFF;

	// Win32 ProcessPowerThrottling & ThreadPowerThrottling (Windows 10 1709+ / Windows 11 22H2+)
	private static final int PROCESS_POWER_THROTTLING = 4;
	private static final int PROCESS_POWER_THROTTLING_CURRENT_VERSION = 1;
	private static final int PROCESS_POWER_THROTTLING_EXECUTION_SPEED = 0x1;
	private static final int PROCESS_POWER_THROTTLING_IGNORE_TIMER_RESOLUTION = 0x4;
	private static final int THREAD_POWER_THROTTLING = 3;
	private static final int THREAD_POWER_THROTTLING_CURRENT_VERSION = 1;
	private static final int THREAD_POWER_THROTTLING_EXECUTION_SPEED = 0x1;
	private static final int THREAD_PRIORITY_BELOW_NORMAL = -1;
	private static final int THREAD_PRIORITY_NORMAL = 0;
	private static final int THREAD_PRIORITY_ABOVE_NORMAL = 1;
	private static final int THREAD_PRIORITY_ERROR_RETURN = 0x7FFFFFFF;
	private static final int THREAD_SET_LIMITED_INFORMATION = 0x0400;
	private static final int THREAD_QUERY_LIMITED_INFORMATION = 0x0800;
	private static final boolean HYBRID_CPU_SETS_ENABLED = !"false".equals(System.getProperty("ephemera.win32.cpuSets"));
	private static final int RESERVED_P_CORES = Math.max(0, Math.min(4, Integer.getInteger("ephemera.win32.reservePCores", 0)));
	private static final String PRESENT_ISOLATE_MODE = System.getProperty("ephemera.win32.presentIsolate", "off");
	private static final boolean BG_WORKER_ECO_QOS = Boolean.getBoolean("ephemera.win32.bgEcoQos");

	// Win32 High-Resolution Waitable Timer (Windows 10 1803+ / Windows 11)
	private static final int CREATE_WAITABLE_TIMER_HIGH_RESOLUTION = 0x00000002;
	private static final int TIMER_WAIT_ACCESS = 0x00100002; // SYNCHRONIZE | TIMER_MODIFY_STATE
	private static final long WAIT_OBJECT_0 = 0L;
	private static final long WAIT_TIMEOUT = 0x102L;

	private static final long BORDERLESS_STRIP_STYLE =
		(long) (User32.WS_CAPTION | User32.WS_THICKFRAME | User32.WS_BORDER | User32.WS_DLGFRAME
			| User32.WS_MINIMIZEBOX | User32.WS_MAXIMIZEBOX | User32.WS_SYSMENU);
	private static final long BORDERLESS_STRIP_EXSTYLE =
		(long) (User32.WS_EX_DLGMODALFRAME | User32.WS_EX_WINDOWEDGE
			| User32.WS_EX_CLIENTEDGE | User32.WS_EX_STATICEDGE);

	/** Injectable native waitable-timer operations for deterministic lifecycle testing. */
	interface NativeTimerOps {
		long createHandle();
		LongBuffer allocDueTimeBuffer();
		long bufferAddress(LongBuffer buf);
		boolean waitNanos(long handle, long dueTimeAddr, long nanos);
		void closeHandle(long handle);
		void freeDueTimeBuffer(LongBuffer buf);
	}

	/**
	 * Coordinates render-thread waitable-timer usage against JVM shutdown cleanup so the shutdown
	 * hook can never free the native due-time buffer or close the handle while a wait is in flight.
	 */
	static final class WaitableTimerGuard {
		private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
		private final NativeTimerOps ops;
		private volatile boolean active;
		private volatile boolean shuttingDown;
		private volatile Thread owner;
		private long handle;
		private LongBuffer dueTimeBuf;
		private long dueTimeAddr;

		WaitableTimerGuard(NativeTimerOps ops) {
			this.ops = ops;
		}

		boolean init(Thread ownerThread) {
			if (shuttingDown || active) {
				return active;
			}
			lock.writeLock().lock();
			long h = 0L;
			LongBuffer buf = null;
			try {
				if (shuttingDown || active) {
					return active;
				}
				h = ops.createHandle();
				if (h == 0L) {
					return false;
				}
				buf = ops.allocDueTimeBuffer();
				if (buf == null) return false;
				long addr = ops.bufferAddress(buf);
				if (addr == 0L) return false;
				this.handle = h;
				this.dueTimeBuf = buf;
				this.dueTimeAddr = addr;
				this.owner = ownerThread;
				h = 0L;
				buf = null;
				this.active = true;
				return true;
			} catch (Throwable t) {
				LOGGER.debug("CREATE_WAITABLE_TIMER_HIGH_RESOLUTION unavailable: {}", t.toString());
				return false;
			} finally {
				if (buf != null) try { ops.freeDueTimeBuffer(buf); } catch (Throwable ignored) {}
				if (h != 0L) try { ops.closeHandle(h); } catch (Throwable ignored) {}
				lock.writeLock().unlock();
			}
		}

		boolean tryParkNanos(long nanos, Thread caller) {
			if (shuttingDown || !active || caller != owner) {
				return false;
			}
			// Never block waiting for shutdown to finish: fall back immediately once shutdown holds the write lock.
			if (!lock.readLock().tryLock()) {
				return false;
			}
			try {
				if (shuttingDown || !active || handle == 0L || dueTimeAddr == 0L) {
					return false;
				}
				return ops.waitNanos(handle, dueTimeAddr, nanos);
			} finally {
				lock.readLock().unlock();
			}
		}

		void shutdown(long maxWaitMs) {
			shuttingDown = true;
			active = false;
			boolean acquired = false;
			try {
				acquired = maxWaitMs == 0L ? lock.writeLock().tryLock()
					: lock.writeLock().tryLock(maxWaitMs, TimeUnit.MILLISECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			if (!acquired) {
				// An in-flight native wait did not finish in time; never free native memory while still in use.
				LOGGER.debug("Skipped freeing Win32 waitable timer because a native wait was still in progress at shutdown");
				return;
			}
			try {
				long h = handle;
				handle = 0L;
				LongBuffer buf = dueTimeBuf;
				dueTimeBuf = null;
				dueTimeAddr = 0L;
				owner = null;
				if (h != 0L) {
					try {
						ops.closeHandle(h);
					} catch (Throwable ignored) {
					}
				}
				if (buf != null) {
					try {
						ops.freeDueTimeBuffer(buf);
					} catch (Throwable ignored) {
					}
				}
			} finally {
				lock.writeLock().unlock();
			}
		}

		boolean isActive() {
			return active && !shuttingDown;
		}
	}

	private static long styledHwnd;
	private static long savedStyle;
	private static long savedExStyle;

	private static boolean librariesLoaded;
	private static WindowsLibrary winmmLib;
	private static WindowsLibrary dwmapiLib;
	private static WindowsLibrary kernel32Lib;
	private static WindowsLibrary user32Lib;

	private static long pTimeBeginPeriod;
	private static long pTimeEndPeriod;
	private static long pDwmSetWindowAttribute;
	private static long pGetCurrentProcess;
	private static long pGetCurrentProcessId;
	private static long pSetProcessInformation;
	private static long pGetCurrentThread;
	private static long pGetCurrentThreadId;
	private static long pGetProcessIdOfThread;
	private static long pOpenThread;
	private static long pSetThreadInformation;
	private static long pSetThreadPriority;
	private static long pGetThreadPriority;
	private static long pGetCurrentProcessorNumber;
	private static long pSetThreadIdealProcessor;
	private static long pQueryThreadCycleTime;
	private static long pGetSystemCpuSetInformation;
	private static long pSetThreadSelectedCpuSets;
	private static long pGetProcessAffinityMask;
	private static volatile int currentProcessId;
	private static final java.util.Set<Integer> WORKER_MAIN_TIDS = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private static final java.util.Set<Integer> CHUNK_BUILD_TIDS = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private static volatile int renderThreadProcessor = -1;
	private static volatile boolean cpuTopologyProbed;
	private static volatile boolean hybridCpuSetsActive;
	private static volatile int[] foregroundCpuSetIds;
	private static volatile int[] presentLaneCpuSetIds;
	private static volatile int[] backgroundCpuSetIds;
	private static volatile boolean[] logicalEfficiencyCore;
	private static final boolean POLL_EVENTS_GATE = !"false".equals(System.getProperty("ephemera.win32.pollEventsGate"));
	private static final long POLL_QUEUE_CHECK_INTERVAL_NS = Math.max(0L,
		Integer.getInteger("ephemera.win32.pollQueueIntervalUs", 250) * 1_000L);

	private static long pCreateWaitableTimerExW;
	private static long pSetWaitableTimer;
	private static long pWaitForSingleObject;
	private static long pCloseHandle;
	private static boolean pollEventsGateArmed;
	private static long lastFullPollEventsNs;
	private static LongBuffer renderCycleBuf;
	private static long renderCycleAddr;

	private static volatile Thread renderThread;
	private static volatile boolean runtimeEnabled;
	private static volatile boolean highResTimerActive;
	private static volatile boolean powerThrottlingOptedOut;
	private static volatile boolean renderThreadHighQosActive;
	private static volatile boolean renderThreadPriorityBoosted;
	private static volatile int savedRenderThreadPriority = Integer.MIN_VALUE;
	private static volatile boolean borderlessActive;
	private static volatile boolean exactBorderlessActive;
	private static volatile boolean shutdownHookRegistered;

	private static final NativeTimerOps TIMER_OPS = new NativeTimerOps() {
		@Override
		public long createHandle() {
			if (pCreateWaitableTimerExW == 0L || pSetWaitableTimer == 0L || pWaitForSingleObject == 0L) {
				return 0L;
			}
			return JNI.invokePPP(0L, 0L, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_WAIT_ACCESS, pCreateWaitableTimerExW);
		}

		@Override
		public LongBuffer allocDueTimeBuffer() {
			return MemoryUtil.memAllocLong(1);
		}

		@Override
		public long bufferAddress(LongBuffer buf) {
			return MemoryUtil.memAddress(buf);
		}

		@Override
		public boolean waitNanos(long handle, long dueTimeAddr, long nanos) {
			long ticks100ns = nanos / 100L;
			if (ticks100ns <= 0L) {
				return true;
			}
			// Frame pacing never produces parks beyond ~2 s (caps are clamped to >= 10 FPS), so
			// deadline bookkeeping is lazy: no extra nanoTime read on the per-frame path.
			long deadline = nanos > 1_900_000_000L ? System.nanoTime() + nanos : 0L;
			MemoryUtil.memPutLong(dueTimeAddr, -ticks100ns);
			int ok = JNI.invokePPPPI(handle, dueTimeAddr, 0, 0L, 0L, 0, pSetWaitableTimer);
			if (ok == 0) {
				return false;
			}
			// The armed one-shot timer fires at the exact deadline, so the wait normally returns
			// via signal; the timeout is only a tight safety net (was: +50 ms with a 10 ms floor,
			// which could park the render thread tens of milliseconds on a timer-path misfire).
			// On a >2 s chunk timeout the timer is still armed, so just wait on it again without
			// re-setting it. A short timeout has already covered the entire requested park.
			long remainingNanos = nanos;
			while (true) {
				long timeoutMs = Math.min(2000L, Math.max(1L, remainingNanos / 1_000_000L + 2L));
				int waitRes = JNI.invokePI(handle, (int) timeoutMs, pWaitForSingleObject);
				if ((waitRes & 0xFFFFFFFFL) == WAIT_OBJECT_0) {
					return true;
				}
				if ((waitRes & 0xFFFFFFFFL) != WAIT_TIMEOUT) {
					return false;
				}
				if (timeoutMs < 2000L) {
					return true;
				}
				remainingNanos = deadline - System.nanoTime();
				if (remainingNanos <= 0L) {
					return true;
				}
			}
		}

		@Override
		public void closeHandle(long handle) {
			if (pCloseHandle != 0L) {
				JNI.invokePI(handle, pCloseHandle);
			}
		}

		@Override
		public void freeDueTimeBuffer(LongBuffer buf) {
			MemoryUtil.memFree(buf);
		}
	};
	private static final WaitableTimerGuard WAIT_TIMER = new WaitableTimerGuard(TIMER_OPS);

	/** Exclusive to a single presentation worker. Never arm the render thread's waitable timer. */
	public static final class PresentRetryTimer implements AutoCloseable {
		private final WaitableTimerGuard timer = new WaitableTimerGuard(TIMER_OPS);

		public PresentRetryTimer() {
			if (runtimeEnabled && !"false".equalsIgnoreCase(System.getProperty("ephemera.vulkan.dxgiPreciseRetry"))) {
				timer.init(Thread.currentThread());
			}
		}

		public boolean waitForRetry() {
			return timer.tryParkNanos(500_000L, Thread.currentThread());
		}

		@Override public void close() {
			timer.shutdown(0L);
		}
	}

	private Win32DisplayRuntime() {}

	/** Called once during client startup on the render thread. */
	public static void init() {
		if (!IS_WINDOWS) {
			return;
		}
		renderThread = Thread.currentThread();
		ensureLibrariesLoaded();
		EphemeraCommon.setBackgroundWorkerHook(Win32DisplayRuntime::configureBackgroundWorkerThread);
		EphemeraCommon.setBackgroundWorkerExitHook(Win32DisplayRuntime::unregisterBackgroundWorkerThread);
		applyRuntimeSettings();
	}

	/**
	 * Applies or reverts the 1 ms timer resolution, high-resolution waitable timer usage, and
	 * Power Throttling / EcoQoS opt-out (process + render thread HighQoS) live from settings.
	 */
	public static synchronized void applyRuntimeSettings() {
		if (!IS_WINDOWS) {
			return;
		}
		ensureLibrariesLoaded();
		boolean enable = EphemeraCommon.config().windowsLowLatencyRuntime;
		runtimeEnabled = enable;
		if (enable) {
			initHybridCpuSets();
			enableHighResTimer();
			initHighResWaitTimer();
			optOutPowerThrottling();
			boostRenderThreadScheduling();
			refreshBackgroundPoolWorkers();
			registerShutdownHook();
		} else {
			disableHighResTimer();
			restoreRenderThreadScheduling();
			restorePowerThrottling();
			refreshBackgroundPoolWorkers();
		}
	}

	private static void ensureLibrariesLoaded() {
		if (librariesLoaded) {
			return;
		}
		librariesLoaded = true;
		winmmLib = tryLoad("winmm");
		if (winmmLib != null) {
			pTimeBeginPeriod = winmmLib.getFunctionAddress("timeBeginPeriod");
			pTimeEndPeriod = winmmLib.getFunctionAddress("timeEndPeriod");
		}
		dwmapiLib = tryLoad("dwmapi");
		if (dwmapiLib != null) {
			pDwmSetWindowAttribute = dwmapiLib.getFunctionAddress("DwmSetWindowAttribute");
		}
		kernel32Lib = tryLoad("kernel32");
		if (kernel32Lib != null) {
			pGetCurrentProcess = kernel32Lib.getFunctionAddress("GetCurrentProcess");
			pGetCurrentProcessId = kernel32Lib.getFunctionAddress("GetCurrentProcessId");
			pSetProcessInformation = kernel32Lib.getFunctionAddress("SetProcessInformation");
			pGetCurrentThread = kernel32Lib.getFunctionAddress("GetCurrentThread");
			pGetCurrentThreadId = kernel32Lib.getFunctionAddress("GetCurrentThreadId");
			pGetProcessIdOfThread = kernel32Lib.getFunctionAddress("GetProcessIdOfThread");
			pOpenThread = kernel32Lib.getFunctionAddress("OpenThread");
			if (pGetCurrentProcessId != 0L) {
				currentProcessId = JNI.invokeI(pGetCurrentProcessId);
			}
			pSetThreadInformation = kernel32Lib.getFunctionAddress("SetThreadInformation");
			pSetThreadPriority = kernel32Lib.getFunctionAddress("SetThreadPriority");
			pGetThreadPriority = kernel32Lib.getFunctionAddress("GetThreadPriority");
			pGetCurrentProcessorNumber = kernel32Lib.getFunctionAddress("GetCurrentProcessorNumber");
			pSetThreadIdealProcessor = kernel32Lib.getFunctionAddress("SetThreadIdealProcessor");
			pQueryThreadCycleTime = kernel32Lib.getFunctionAddress("QueryThreadCycleTime");
			pGetSystemCpuSetInformation = kernel32Lib.getFunctionAddress("GetSystemCpuSetInformation");
			pSetThreadSelectedCpuSets = kernel32Lib.getFunctionAddress("SetThreadSelectedCpuSets");
			pGetProcessAffinityMask = kernel32Lib.getFunctionAddress("GetProcessAffinityMask");
			pCreateWaitableTimerExW = kernel32Lib.getFunctionAddress("CreateWaitableTimerExW");
			pSetWaitableTimer = kernel32Lib.getFunctionAddress("SetWaitableTimer");
			pWaitForSingleObject = kernel32Lib.getFunctionAddress("WaitForSingleObject");
			pCloseHandle = kernel32Lib.getFunctionAddress("CloseHandle");
		}
		user32Lib = tryLoad("user32");
	}

	/**
	 * Arms or disarms the pure user-mode 250 us throttle for {@code RenderSystem.pollEvents()}.
	 * Any state transition forces the next poll to run {@code glfwPollEvents()} immediately.
	 */
	public static void setPollEventsGateArmed(boolean armed) {
		if (pollEventsGateArmed != armed) {
			pollEventsGateArmed = armed;
			lastFullPollEventsNs = 0L;
		}
	}

	/** Render-thread signal for buffered, uncapped, focused gameplay outside capture. */
	public static boolean isPollEventsGateArmed() {
		return POLL_EVENTS_GATE && POLL_QUEUE_CHECK_INTERVAL_NS > 0L && pollEventsGateArmed
			&& Thread.currentThread() == renderThread;
	}

	/** Forces the next {@code RenderSystem.pollEvents()} call to run {@code glfwPollEvents()}. */
	public static void forceNextPollEvents() {
		lastFullPollEventsNs = 0L;
	}

	/**
	 * Returns {@code true} when {@code GLFW.glfwPollEvents()} should execute on this frame.
	 *
	 * <p>Uses a pure user-mode {@code System.nanoTime()} interval (default 250 us = up to 4 kHz)
	 * with zero Win32 kernel syscalls (avoiding {@code GetQueueStatus}, which takes ~330-435 ns
	 * and acquires win32k's shared USER lock), while still letting Windows coalesce high-rate
	 * legacy {@code WM_MOUSEMOVE} messages between polls at 4,000-6,000 FPS.
	 */
	public static boolean shouldRunGlfwPollEvents() {
		if (!IS_WINDOWS || !POLL_EVENTS_GATE || !pollEventsGateArmed || POLL_QUEUE_CHECK_INTERVAL_NS <= 0L
			|| Thread.currentThread() != renderThread) {
			return true;
		}
		long now = System.nanoTime();
		if (lastFullPollEventsNs != 0L && now - lastFullPollEventsNs < POLL_QUEUE_CHECK_INTERVAL_NS) {
			return false;
		}
		lastFullPollEventsNs = now;
		return true;
	}

	private static WindowsLibrary tryLoad(String name) {
		try {
			return new WindowsLibrary(name);
		} catch (Throwable t) {
			LOGGER.debug("Optional Win32 library {} unavailable: {}", name, t.toString());
			return null;
		}
	}

	private static void enableHighResTimer() {
		if (highResTimerActive || pTimeBeginPeriod == 0L) {
			return;
		}
		try {
			int res = JNI.invokeI(1, pTimeBeginPeriod);
			if (res == 0) { // TIMERR_NOERROR
				highResTimerActive = true;
				LOGGER.info("Enabled Windows 1 ms high-resolution timer (timeBeginPeriod)");
			}
		} catch (Throwable t) {
			LOGGER.debug("timeBeginPeriod(1) failed: {}", t.toString());
		}
	}

	private static void disableHighResTimer() {
		if (!highResTimerActive || pTimeEndPeriod == 0L) {
			return;
		}
		highResTimerActive = false;
		try {
			JNI.invokeI(1, pTimeEndPeriod);
		} catch (Throwable ignored) {
		}
	}

	private static void optOutPowerThrottling() {
		if (powerThrottlingOptedOut || pGetCurrentProcess == 0L || pSetProcessInformation == 0L) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long hProcess = JNI.invokeP(pGetCurrentProcess);
			// Try both EXECUTION_SPEED and IGNORE_TIMER_RESOLUTION (Win11 22H2+); fall back to EXECUTION_SPEED alone on Win10.
			int combined = PROCESS_POWER_THROTTLING_EXECUTION_SPEED | PROCESS_POWER_THROTTLING_IGNORE_TIMER_RESOLUTION;
			if (setPowerThrottling(stack, hProcess, combined, 0)
				|| setPowerThrottling(stack, hProcess, PROCESS_POWER_THROTTLING_EXECUTION_SPEED, 0)) {
				powerThrottlingOptedOut = true;
				LOGGER.info("Opted out of Windows Power Throttling / EcoQoS & timer-resolution throttling");
			}
		} catch (Throwable t) {
			LOGGER.debug("SetProcessInformation(ProcessPowerThrottling) unavailable: {}", t.toString());
		}
	}

	private static void restorePowerThrottling() {
		if (!powerThrottlingOptedOut || pGetCurrentProcess == 0L || pSetProcessInformation == 0L) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long hProcess = JNI.invokeP(pGetCurrentProcess);
			// ControlMask=0, StateMask=0 returns process power throttling control to OS defaults.
			if (setPowerThrottling(stack, hProcess, 0, 0)) {
				powerThrottlingOptedOut = false;
				LOGGER.info("Restored default Windows Power Throttling / EcoQoS policy");
			}
		} catch (Throwable t) {
			LOGGER.debug("Could not restore Windows Power Throttling policy: {}", t.toString());
		}
	}

	private static boolean setPowerThrottling(MemoryStack stack, long hProcess, int controlMask, int stateMask) {
		IntBuffer state = stack.callocInt(3);
		state.put(0, PROCESS_POWER_THROTTLING_CURRENT_VERSION);
		state.put(1, controlMask);
		state.put(2, stateMask);
		long addr = MemoryUtil.memAddress(state);
		return JNI.invokePPI(hProcess, PROCESS_POWER_THROTTLING, addr, 12, pSetProcessInformation) != 0;
	}

	/**
	 * Marks the render thread as HighQoS ({@code ThreadPowerThrottling} disabled) and
	 * {@code THREAD_PRIORITY_ABOVE_NORMAL} so Windows 11 hybrid CPU schedulers (Intel P/E cores,
	 * AMD X3D) keep rendering on performance cores even when unfocused or on a secondary monitor.
	 */
	private static void boostRenderThreadScheduling() {
		if (Thread.currentThread() != renderThread || pGetCurrentThread == 0L) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long hThread = JNI.invokeP(pGetCurrentThread);
			if (!renderThreadHighQosActive && pSetThreadInformation != 0L) {
				if (setThreadPowerThrottling(stack, hThread, THREAD_POWER_THROTTLING_EXECUTION_SPEED, 0)) {
					renderThreadHighQosActive = true;
				}
			}
			if (!renderThreadPriorityBoosted && pSetThreadPriority != 0L) {
				int curPrio = pGetThreadPriority != 0L ? JNI.invokePI(hThread, pGetThreadPriority) : THREAD_PRIORITY_NORMAL;
				// Never downgrade an already-higher priority (e.g. Minecraft's Thread.setPriority(10) -> HIGHEST).
				if (curPrio != THREAD_PRIORITY_ERROR_RETURN && curPrio < THREAD_PRIORITY_ABOVE_NORMAL) {
					if (JNI.invokePI(hThread, THREAD_PRIORITY_ABOVE_NORMAL, pSetThreadPriority) != 0) {
						savedRenderThreadPriority = curPrio;
						renderThreadPriorityBoosted = true;
					}
				}
			}
			applyForegroundCpuSet(stack, hThread);
			if (renderThreadHighQosActive || renderThreadPriorityBoosted) {
				int finalPrio = pGetThreadPriority != 0L ? JNI.invokePI(hThread, pGetThreadPriority) : Integer.MIN_VALUE;
				LOGGER.info("Enabled render-thread HighQoS P-core scheduling (threadHighQoS={}, aboveNormalPriority={}, nativePriority={}, hybridCpuSets={})",
					renderThreadHighQosActive, renderThreadPriorityBoosted, finalPrio, hybridCpuSetsActive);
			}
		} catch (Throwable t) {
			LOGGER.debug("Render-thread HighQoS scheduling unavailable: {}", t.toString());
		}
	}

	private static void restoreRenderThreadScheduling() {
		if (Thread.currentThread() != renderThread || pGetCurrentThread == 0L) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long hThread = JNI.invokeP(pGetCurrentThread);
			clearThreadCpuSet(hThread);
			if (renderThreadHighQosActive && pSetThreadInformation != 0L) {
				if (setThreadPowerThrottling(stack, hThread, 0, 0)) {
					renderThreadHighQosActive = false;
				}
			}
			if (renderThreadPriorityBoosted && pSetThreadPriority != 0L) {
				int curPrio = pGetThreadPriority != 0L ? JNI.invokePI(hThread, pGetThreadPriority) : THREAD_PRIORITY_ABOVE_NORMAL;
				int restoreTo = savedRenderThreadPriority != Integer.MIN_VALUE ? savedRenderThreadPriority : THREAD_PRIORITY_NORMAL;
				// Only restore a priority Ephemera still owns; leave Minecraft's HIGHEST priority untouched.
				if (curPrio == THREAD_PRIORITY_ABOVE_NORMAL) {
					JNI.invokePI(hThread, restoreTo, pSetThreadPriority);
				}
				savedRenderThreadPriority = Integer.MIN_VALUE;
				renderThreadPriorityBoosted = false;
			}
		} catch (Throwable ignored) {
		}
	}

	/**
	 * Enumerates Windows CPU sets once to classify hybrid P-cores vs E-cores. Reserves 4 whole
	 * physical P-cores (both SMT siblings, avoiding core 0) outside the background-worker CPU set
	 * while leaving AMD/NVIDIA driver threads completely unrestricted (per-thread sets only).
	 * Fails open on homogeneous CPUs, multi-group machines, or custom user affinity masks.
	 */
	private static synchronized void initHybridCpuSets() {
		if (cpuTopologyProbed) {
			return;
		}
		cpuTopologyProbed = true;
		if (!IS_WINDOWS || !HYBRID_CPU_SETS_ENABLED || org.lwjgl.system.Pointer.POINTER_SIZE != 8
			|| pGetSystemCpuSetInformation == 0L || pSetThreadSelectedCpuSets == 0L || pGetCurrentProcess == 0L) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long hProcess = JNI.invokeP(pGetCurrentProcess);
			if (pGetProcessAffinityMask != 0L) {
				LongBuffer procMask = stack.callocLong(1);
				LongBuffer sysMask = stack.callocLong(1);
				if (JNI.invokePPPI(hProcess, MemoryUtil.memAddress(procMask), MemoryUtil.memAddress(sysMask), pGetProcessAffinityMask) != 0) {
					if (procMask.get(0) != sysMask.get(0)) {
						LOGGER.info("Hybrid CPU sets stood down: custom process affinity mask detected");
						return;
					}
				}
			}
			IntBuffer returnedLen = stack.callocInt(1);
			JNI.invokePPPI(0L, 0, MemoryUtil.memAddress(returnedLen), hProcess, 0, pGetSystemCpuSetInformation);
			int bytes = returnedLen.get(0);
			if (bytes <= 0 || bytes > 1_048_576) {
				return;
			}
			long buf = MemoryUtil.nmemCalloc(1L, bytes);
			if (buf == 0L) {
				return;
			}
			try {
				returnedLen.put(0, 0);
				if (JNI.invokePPPI(buf, bytes, MemoryUtil.memAddress(returnedLen), hProcess, 0, pGetSystemCpuSetInformation) == 0) {
					return;
				}
				int total = returnedLen.get(0);
				if (total <= 0 || total > bytes) {
					return;
				}
				int[] ids = new int[256];
				int[] logical = new int[256];
				int[] cores = new int[256];
				int[] eff = new int[256];
				int count = 0;
				int minEff = Integer.MAX_VALUE;
				int maxEff = Integer.MIN_VALUE;
				int maxLogical = -1;
				int offset = 0;
				while (offset + 20 <= total && count < 256) {
					int size = MemoryUtil.memGetInt(buf + offset);
					if (size < 20 || offset + size > total) {
						break;
					}
					int type = MemoryUtil.memGetInt(buf + offset + 4);
					if (type == 0) { // CpuSetInformation
						int group = MemoryUtil.memGetShort(buf + offset + 12) & 0xFFFF;
						if (group != 0) {
							return; // Multi-group CPU: fail open
						}
						int id = MemoryUtil.memGetInt(buf + offset + 8);
						int lp = MemoryUtil.memGetByte(buf + offset + 14) & 0xFF;
						int core = MemoryUtil.memGetByte(buf + offset + 15) & 0xFF;
						int cls = MemoryUtil.memGetByte(buf + offset + 18) & 0xFF;
						ids[count] = id;
						logical[count] = lp;
						cores[count] = core;
						eff[count] = cls;
						if (cls < minEff) minEff = cls;
						if (cls > maxEff) maxEff = cls;
						if (lp > maxLogical) maxLogical = lp;
						count++;
					}
					offset += size;
				}
				if (count == 0 || minEff == maxEff) {
					return; // Homogeneous CPU
				}
				boolean[] isEff = new boolean[maxLogical + 1];
				int[] pCoreOrder = new int[count];
				int pCoreCount = 0;
				int fgCount = 0;
				for (int i = 0; i < count; i++) {
					if (eff[i] == maxEff) {
						fgCount++;
						int c = cores[i];
						boolean seen = false;
						for (int j = 0; j < pCoreCount; j++) {
							if (pCoreOrder[j] == c) {
								seen = true;
								break;
							}
						}
						if (!seen) {
							pCoreOrder[pCoreCount++] = c;
						}
					} else {
						isEff[logical[i]] = true;
					}
				}
				logicalEfficiencyCore = isEff;
				if (pCoreCount < 6 || fgCount == 0) {
					return;
				}
				// Optionally reserve physical P-cores (avoiding core 0 when possible) outside the
				// background set. Default is 0 reserved cores: foreground threads stay pinned to all
				// P-cores at HighQoS + ABOVE_NORMAL while background workers keep full CPU access at
				// BELOW_NORMAL so worldgen / chunk loading maintains baseline throughput.
				int reserveTarget = Math.min(RESERVED_P_CORES, Math.max(0, pCoreCount - 2));
				int[] reservedCores = new int[reserveTarget];
				int reservedCount = 0;
				for (int i = 0; i < pCoreCount && reservedCount < reserveTarget; i++) {
					if (pCoreOrder[i] != 0) {
						reservedCores[reservedCount++] = pCoreOrder[i];
					}
				}
				for (int i = 0; i < pCoreCount && reservedCount < reserveTarget; i++) {
					if (pCoreOrder[i] == 0) {
						reservedCores[reservedCount++] = 0;
					}
				}
				boolean isolateSibling = "sibling".equalsIgnoreCase(PRESENT_ISOLATE_MODE);
				boolean isolateCore = "core".equalsIgnoreCase(PRESENT_ISOLATE_MODE);
				int presentCore = -1;
				int presentPrimaryId = -1;
				int presentSiblingId = -1;
				if ((isolateSibling || isolateCore) && pCoreCount >= 6) {
					for (int i = 0; i < pCoreCount; i++) {
						if (pCoreOrder[i] != 0) {
							presentCore = pCoreOrder[i];
							break;
						}
					}
					if (presentCore < 0) presentCore = pCoreOrder[0];
					for (int i = 0; i < count; i++) {
						if (eff[i] == maxEff && cores[i] == presentCore) {
							if (presentPrimaryId < 0) presentPrimaryId = ids[i];
							else if (presentSiblingId < 0) presentSiblingId = ids[i];
						}
					}
				}
				int[] fgTmp = new int[fgCount];
				int[] bgTmp = new int[count];
				int fgIdx = 0;
				int bgIdx = 0;
				for (int i = 0; i < count; i++) {
					boolean isPresCore = presentCore >= 0 && eff[i] == maxEff && cores[i] == presentCore;
					if (eff[i] == maxEff && !isPresCore) {
						fgTmp[fgIdx++] = ids[i];
					}
					boolean reserved = false;
					if (reservedCount > 0 && eff[i] == maxEff) {
						for (int r = 0; r < reservedCount; r++) {
							if (cores[i] == reservedCores[r]) {
								reserved = true;
								break;
							}
						}
					}
					if (!reserved && isolateSibling && ids[i] == presentSiblingId) {
						reserved = true;
					} else if (!reserved && isolateCore && isPresCore) {
						reserved = true;
					}
					if (!reserved) {
						bgTmp[bgIdx++] = ids[i];
					}
				}
				int[] fgIds = new int[fgIdx > 0 ? fgIdx : fgCount];
				if (fgIdx > 0) {
					System.arraycopy(fgTmp, 0, fgIds, 0, fgIdx);
				} else {
					for (int i = 0, k = 0; i < count; i++) {
						if (eff[i] == maxEff) fgIds[k++] = ids[i];
					}
				}
				int[] presIds = null;
				if (presentPrimaryId >= 0) {
					if (isolateCore && presentSiblingId >= 0) {
						presIds = new int[]{presentPrimaryId, presentSiblingId};
					} else {
						presIds = new int[]{presentPrimaryId};
					}
				}
				int[] bgIds = null;
				if (bgIdx < count && bgIdx >= 4) {
					bgIds = new int[bgIdx];
					System.arraycopy(bgTmp, 0, bgIds, 0, bgIdx);
				}
				foregroundCpuSetIds = fgIds;
				presentLaneCpuSetIds = presIds;
				backgroundCpuSetIds = bgIds;
				hybridCpuSetsActive = true;
				LOGGER.info("Detected hybrid CPU topology ({} P-cores / {} logical fg, {} logical bg, {} P-cores reserved, presentIsolate={})",
					pCoreCount, fgIds.length, bgIds != null ? bgIds.length : count, bgIds != null ? reservedCount : 0,
					presIds != null ? PRESENT_ISOLATE_MODE : "off");
			} finally {
				MemoryUtil.nmemFree(buf);
			}
		} catch (Throwable t) {
			LOGGER.debug("GetSystemCpuSetInformation unavailable: {}", t.toString());
		}
	}

	private static boolean applyForegroundCpuSet(MemoryStack stack, long hThread) {
		int[] ids = foregroundCpuSetIds;
		if (!hybridCpuSetsActive || ids == null || pSetThreadSelectedCpuSets == 0L) {
			return false;
		}
		IntBuffer buf = stack.ints(ids);
		return JNI.invokePPI(hThread, MemoryUtil.memAddress(buf), ids.length, pSetThreadSelectedCpuSets) != 0;
	}

	private static boolean applyBackgroundCpuSet(MemoryStack stack, long hThread) {
		int[] ids = backgroundCpuSetIds;
		if (!hybridCpuSetsActive || ids == null || pSetThreadSelectedCpuSets == 0L) {
			return false;
		}
		IntBuffer buf = stack.ints(ids);
		return JNI.invokePPI(hThread, MemoryUtil.memAddress(buf), ids.length, pSetThreadSelectedCpuSets) != 0;
	}

	private static boolean clearThreadCpuSet(long hThread) {
		return pSetThreadSelectedCpuSets != 0L && JNI.invokePPI(hThread, 0L, 0, pSetThreadSelectedCpuSets) != 0;
	}

	private static void applyBackgroundSchedulingToHandle(MemoryStack stack, long hThread, boolean active) {
		if (active) {
			if (pSetThreadPriority != 0L) {
				JNI.invokePI(hThread, THREAD_PRIORITY_BELOW_NORMAL, pSetThreadPriority);
			}
			if (backgroundCpuSetIds != null) {
				applyBackgroundCpuSet(stack, hThread);
			} else {
				clearThreadCpuSet(hThread);
			}
			if (BG_WORKER_ECO_QOS && pSetThreadInformation != 0L) {
				setThreadPowerThrottling(stack, hThread, THREAD_POWER_THROTTLING_EXECUTION_SPEED, THREAD_POWER_THROTTLING_EXECUTION_SPEED);
			}
		} else {
			clearThreadCpuSet(hThread);
			// Restore to BELOW_NORMAL matching UtilWorkerPriorityMixin's Java priority 4 (NORM_PRIORITY - 1).
			if (pSetThreadPriority != 0L) {
				JNI.invokePI(hThread, THREAD_PRIORITY_BELOW_NORMAL, pSetThreadPriority);
			}
			if (BG_WORKER_ECO_QOS && pSetThreadInformation != 0L) {
				setThreadPowerThrottling(stack, hThread, 0, 0);
			}
		}
	}

	private static boolean isWorkerMainThread() {
		String name = Thread.currentThread().getName();
		return name != null && name.startsWith("Worker-Main");
	}

	/**
	 * Configures a background worldgen or chunk-meshing worker thread on its own OS thread:
	 * registers its Win32 thread ID for deterministic refreshes, applies
	 * {@code THREAD_PRIORITY_BELOW_NORMAL}, and steers it onto the configured background CPU set
	 * (unrestricted by default when {@code reservePCores=0}) without touching GPU driver threads.
	 */
	public static void configureBackgroundWorkerThread() {
		if (!IS_WINDOWS) {
			return;
		}
		ensureLibrariesLoaded();
		if (pGetCurrentThread == 0L) {
			return;
		}
		int tid = pGetCurrentThreadId != 0L ? JNI.invokeI(pGetCurrentThreadId) : 0;
		if (tid != 0) {
			if (isWorkerMainThread()) {
				WORKER_MAIN_TIDS.add(tid);
			} else {
				CHUNK_BUILD_TIDS.add(tid);
			}
		}
		boolean active = runtimeEnabled && EphemeraCommon.config().windowsLowLatencyRuntime;
		if (active && !cpuTopologyProbed) {
			initHybridCpuSets();
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long hThread = JNI.invokeP(pGetCurrentThread);
			applyBackgroundSchedulingToHandle(stack, hThread, active);
		} catch (Throwable ignored) {
		}
	}

	/** Removes the current background worker's Win32 thread ID on thread exit. */
	public static void unregisterBackgroundWorkerThread() {
		if (!IS_WINDOWS || pGetCurrentThreadId == 0L) {
			return;
		}
		try {
			int tid = JNI.invokeI(pGetCurrentThreadId);
			if (tid != 0) {
				WORKER_MAIN_TIDS.remove(tid);
				CHUNK_BUILD_TIDS.remove(tid);
			}
		} catch (Throwable ignored) {
		}
	}

	private static void refreshRegisteredTidSet(MemoryStack stack, java.util.Set<Integer> tids, boolean active) {
		if (tids.isEmpty() || pOpenThread == 0L || pCloseHandle == 0L) {
			return;
		}
		int pid = currentProcessId;
		int access = THREAD_SET_LIMITED_INFORMATION | (pGetProcessIdOfThread != 0L && pid != 0 ? THREAD_QUERY_LIMITED_INFORMATION : 0);
		for (Integer tidObj : tids) {
			int tid = tidObj;
			// invokePPPP exists across both LWJGL 3.3.3 (1.21.11) and 3.4.x; Win64 passes the three
			// scalar arguments zero-extended in RCX, RDX, R8 identically to DWORD/BOOL/DWORD.
			long hThread = JNI.invokePPPP((long) access, 0L, (long) tid, pOpenThread);
			if (hThread != 0L) {
				try {
					if (pGetProcessIdOfThread != 0L && pid != 0 && JNI.invokePI(hThread, pGetProcessIdOfThread) != pid) {
						tids.remove(tidObj);
						continue;
					}
					applyBackgroundSchedulingToHandle(stack, hThread, active);
				} finally {
					JNI.invokePI(hThread, pCloseHandle);
				}
			} else {
				tids.remove(tidObj);
			}
		}
	}

	private static void refreshBackgroundPoolWorkers() {
		boolean active = runtimeEnabled && EphemeraCommon.config().windowsLowLatencyRuntime;
		// Deterministically steer every registered live background worker OS thread via OpenThread.
		if (!WORKER_MAIN_TIDS.isEmpty() || !CHUNK_BUILD_TIDS.isEmpty()) {
			try (MemoryStack stack = MemoryStack.stackPush()) {
				refreshRegisteredTidSet(stack, WORKER_MAIN_TIDS, active);
				refreshRegisteredTidSet(stack, CHUNK_BUILD_TIDS, active);
			} catch (Throwable ignored) {
			}
		}
		// Workers spawned during early JVM bootstrap before Win32DisplayRuntime.init() have not yet
		// registered their TIDs in onStart(); fan out lightweight registration tasks to catch them.
		java.util.concurrent.ForkJoinPool pool = EphemeraCommon.backgroundPool();
		if (pool == null || pool.isShutdown()) {
			return;
		}
		int poolSize = pool.getPoolSize();
		if (poolSize > 0 && WORKER_MAIN_TIDS.size() < poolSize) {
			int tasks = Math.min(pool.getParallelism() * 2, 64);
			for (int i = 0; i < tasks; i++) {
				try {
					pool.execute(() -> {
						int tid = pGetCurrentThreadId != 0L ? JNI.invokeI(pGetCurrentThreadId) : 0;
						boolean added = tid != 0 && !WORKER_MAIN_TIDS.contains(tid);
						configureBackgroundWorkerThread();
						if (added) {
							Thread.yield();
						}
					});
				} catch (Throwable ignored) {
					break;
				}
			}
		}
	}

	/** True when {@code logicalProcessor} belongs to an efficiency class below the CPU's P-cores. */
	public static boolean isEfficiencyCore(int logicalProcessor) {
		boolean[] map = logicalEfficiencyCore;
		if (map != null && logicalProcessor >= 0 && logicalProcessor < map.length) {
			return map[logicalProcessor];
		}
		return false;
	}

	private static boolean setThreadPowerThrottling(MemoryStack stack, long hThread, int controlMask, int stateMask) {
		IntBuffer state = stack.callocInt(3);
		state.put(0, THREAD_POWER_THROTTLING_CURRENT_VERSION);
		state.put(1, controlMask);
		state.put(2, stateMask);
		long addr = MemoryUtil.memAddress(state);
		return JNI.invokePPI(hThread, THREAD_POWER_THROTTLING, addr, 12, pSetThreadInformation) != 0;
	}

	public static boolean shouldRaiseThreadPriority(int currentPriority, int minPriority) {
		return currentPriority != THREAD_PRIORITY_ERROR_RETURN && currentPriority < minPriority;
	}

	private static boolean raiseThreadPriorityAtLeast(long hThread, int minPriority) {
		if (pSetThreadPriority == 0L || pGetThreadPriority == 0L) {
			return false;
		}
		int curPrio = JNI.invokePI(hThread, pGetThreadPriority);
		if (!shouldRaiseThreadPriority(curPrio, minPriority)) {
			return false;
		}
		return JNI.invokePI(hThread, minPriority, pSetThreadPriority) != 0;
	}

	/**
	 * Marks a latency-critical worker thread (such as {@code Ephemera-VkPresent}) as HighQoS so
	 * Windows 11 hybrid schedulers never demote present/submit calls onto an E-core. Never
	 * downgrades a thread already running at a higher native priority (e.g. {@code HIGHEST}).
	 */
	public static void boostCurrentThreadHighQoS() {
		if (!IS_WINDOWS || !EphemeraCommon.config().windowsLowLatencyRuntime) {
			return;
		}
		ensureLibrariesLoaded();
		if (pGetCurrentThread == 0L) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long hThread = JNI.invokeP(pGetCurrentThread);
			if (pSetThreadInformation != 0L) {
				setThreadPowerThrottling(stack, hThread, THREAD_POWER_THROTTLING_EXECUTION_SPEED, 0);
			}
			raiseThreadPriorityAtLeast(hThread, THREAD_PRIORITY_ABOVE_NORMAL);
			if (!cpuTopologyProbed) {
				initHybridCpuSets();
			}
			applyForegroundCpuSet(stack, hThread);
		} catch (Throwable ignored) {
		}
	}

	/**
	 * Marks the current thread as HighQoS on foreground P-cores while preserving
	 * {@code THREAD_PRIORITY_NORMAL} (for testing scheduler contention against background workers).
	 */
	public static void boostCurrentThreadNormalPrioHighQoS() {
		if (!IS_WINDOWS || !EphemeraCommon.config().windowsLowLatencyRuntime) {
			return;
		}
		ensureLibrariesLoaded();
		if (pGetCurrentThread == 0L) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long hThread = JNI.invokeP(pGetCurrentThread);
			if (pSetThreadInformation != 0L) {
				setThreadPowerThrottling(stack, hThread, THREAD_POWER_THROTTLING_EXECUTION_SPEED, 0);
			}
			if (pSetThreadPriority != 0L) {
				JNI.invokePI(hThread, THREAD_PRIORITY_NORMAL, pSetThreadPriority);
			}
			if (!cpuTopologyProbed) {
				initHybridCpuSets();
			}
			applyForegroundCpuSet(stack, hThread);
		} catch (Throwable ignored) {
		}
	}

	/**
	 * Marks a dedicated presentation lane thread (e.g. {@code Ephemera-VkPresent2} or
	 * {@code Ephemera-DxgiPresent}) as HighQoS and applies the isolated present-lane CPU set when
	 * {@code -Dephemera.win32.presentIsolate=sibling|core} is active (otherwise foreground P-cores).
	 */
	public static void boostPresentLaneHighQoS() {
		if (!IS_WINDOWS || !EphemeraCommon.config().windowsLowLatencyRuntime) {
			return;
		}
		ensureLibrariesLoaded();
		if (pGetCurrentThread == 0L) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long hThread = JNI.invokeP(pGetCurrentThread);
			if (pSetThreadInformation != 0L) {
				setThreadPowerThrottling(stack, hThread, THREAD_POWER_THROTTLING_EXECUTION_SPEED, 0);
			}
			// Never downgrade Ephemera-DxgiPresent from Thread.MAX_PRIORITY (HIGHEST / base 10) to ABOVE_NORMAL (base 9).
			raiseThreadPriorityAtLeast(hThread, THREAD_PRIORITY_ABOVE_NORMAL);
			if (!cpuTopologyProbed) {
				initHybridCpuSets();
			}
			int[] presIds = presentLaneCpuSetIds;
			if (hybridCpuSetsActive && presIds != null && pSetThreadSelectedCpuSets != 0L) {
				IntBuffer buf = stack.ints(presIds);
				JNI.invokePPI(hThread, MemoryUtil.memAddress(buf), presIds.length, pSetThreadSelectedCpuSets);
			} else {
				applyForegroundCpuSet(stack, hThread);
			}
		} catch (Throwable ignored) {
		}
	}

	/** Current Windows logical processor index, or -1 if unavailable. */
	public static int currentProcessorNumber() {
		if (!IS_WINDOWS) {
			return -1;
		}
		ensureLibrariesLoaded();
		if (pGetCurrentProcessorNumber == 0L) {
			return -1;
		}
		try {
			return JNI.invokeI(pGetCurrentProcessorNumber);
		} catch (Throwable ignored) {
			return -1;
		}
	}

	/** Current thread's hardware CPU cycle counter via {@code QueryThreadCycleTime}, or 0 if unavailable. */
	public static long currentThreadCycles() {
		if (!IS_WINDOWS) {
			return 0L;
		}
		ensureLibrariesLoaded();
		if (pGetCurrentThread == 0L || pQueryThreadCycleTime == 0L) {
			return 0L;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long hThread = JNI.invokeP(pGetCurrentThread);
			LongBuffer out = stack.mallocLong(1);
			return JNI.invokePPI(hThread, MemoryUtil.memAddress(out), pQueryThreadCycleTime) != 0 ? out.get(0) : 0L;
		} catch (Throwable ignored) {
			return 0L;
		}
	}

	/**
	 * Allocation-free, zero-stack-push render-thread cycle read for stall attribution.
	 * Distinguishes blocked/preempted native waits (~0.5M cycles/20ms) from CPU spinning (~40M cycles/20ms).
	 */
	public static long renderThreadCyclesFast() {
		if (!IS_WINDOWS || pQueryThreadCycleTime == 0L || Thread.currentThread() != renderThread) {
			return 0L;
		}
		long addr = renderCycleAddr;
		if (addr == 0L) {
			renderCycleBuf = MemoryUtil.memAllocLong(1);
			addr = MemoryUtil.memAddress(renderCycleBuf);
			renderCycleAddr = addr;
		}
		// (HANDLE)-2 is the documented Win32 pseudo-handle for the current thread (no GetCurrentThread call needed).
		return JNI.invokePPI(-2L, addr, pQueryThreadCycleTime) != 0 ? MemoryUtil.memGetLong(addr) : 0L;
	}

	/** Render thread: remembers the logical processor it is running on for {@link #preferCoreAwayFromRenderThread}. */
	public static void noteRenderThreadProcessor() {
		if (!IS_WINDOWS) {
			return;
		}
		ensureLibrariesLoaded();
		if (pGetCurrentProcessorNumber == 0L) {
			return;
		}
		try {
			renderThreadProcessor = JNI.invokeI(pGetCurrentProcessorNumber);
		} catch (Throwable ignored) {
		}
	}

	/**
	 * Hints the scheduler to run the current worker on another physical core than the render
	 * thread. Only the ideal processor changes, never the affinity mask, so Windows still moves
	 * the thread when that core is busy. Assumes SMT siblings are adjacent logical processors.
	 */
	public static void preferCoreAwayFromRenderThread() {
		int render = renderThreadProcessor;
		if (!IS_WINDOWS || render < 0 || !EphemeraCommon.config().windowsLowLatencyRuntime) {
			return;
		}
		ensureLibrariesLoaded();
		if (pGetCurrentThread == 0L || pSetThreadIdealProcessor == 0L) {
			return;
		}
		int ideal = idealProcessorAwayFrom(render, Runtime.getRuntime().availableProcessors());
		if (ideal < 0) {
			return;
		}
		try {
			long hThread = JNI.invokeP(pGetCurrentThread);
			JNI.invokePI(hThread, ideal, pSetThreadIdealProcessor);
		} catch (Throwable ignored) {
		}
	}

	/** Two logical processors away (outside the render thread's SMT pair), or -1 if there is no room. */
	static int idealProcessorAwayFrom(int render, int processors) {
		if (processors < 4 || render < 0 || render >= processors || processors > 64) {
			return -1;
		}
		int pairBase = render & ~1;
		return pairBase >= 2 ? pairBase - 2 : pairBase + 2;
	}

	private static void initHighResWaitTimer() {
		if (WAIT_TIMER.isActive()) {
			return;
		}
		if (WAIT_TIMER.init(Thread.currentThread())) {
			LOGGER.info("Enabled Windows high-resolution waitable timer (CREATE_WAITABLE_TIMER_HIGH_RESOLUTION)");
		}
	}

	/**
	 * Sleeps the render thread for {@code nanos} using Windows' 0.5 ms high-resolution waitable
	 * timer when active, eliminating {@code LockSupport.parkNanos}'s 1-2.5 ms Windows tick
	 * oversleeps while yielding the CPU cleanly to capture/encoding processes (OBS, Discord).
	 */
	public static void parkNanos(long nanos) {
		if (nanos <= 0L) {
			return;
		}
		if (runtimeEnabled && WAIT_TIMER.tryParkNanos(nanos, Thread.currentThread())) {
			return;
		}
		if (runtimeEnabled && WAIT_TIMER.isActive()) {
			// The timer is live but this attempt failed before waiting (instantaneous
			// WAIT_FAILED, or a shutdown race holding the guard's write lock): keep the
			// fallback park short so no failure mode can ever double the sleep past the
			// caller's deadline and a racing shutdown drains quickly. The pacer re-parks
			// (bounded retries) and spins to the exact deadline, so the early wake is
			// corrected without any nanoTime() on the hot success path.
			EphemeraFramePacer.parkKeepingInterrupt(Math.min(nanos, 1_000_000L));
			return;
		}
		// Timer never initialized (pre-1803 Windows / runtime off): keep the full-length
		// vanilla-style park — LockSupport's tick overshoot here is what the high-resolution
		// timer path exists to avoid, but capping would wake the frame pacer early every frame.
		EphemeraFramePacer.parkKeepingInterrupt(nanos);
	}

	private static synchronized void shutdownCleanup() {
		runtimeEnabled = false;
		disableHighResTimer();
		restorePowerThrottling();
		WAIT_TIMER.shutdown(2500L);
	}

	private static void registerShutdownHook() {
		if (shutdownHookRegistered) {
			return;
		}
		shutdownHookRegistered = true;
		try {
			Runtime.getRuntime().addShutdownHook(new Thread(Win32DisplayRuntime::shutdownCleanup, "Ephemera-Win32Cleanup"));
		} catch (Throwable ignored) {
		}
	}

	/**
	 * Records the borderless fullscreen state of the game window. An exact-size ({@code flip})
	 * window also loses the Windows 11 rounded corners and DWM border: neither is visible on a
	 * monitor-sized window, but either can keep DWM from promoting it to Independent Flip.
	 */
	public static void onBorderlessChanged(long hwnd, boolean borderless, boolean flip) {
		onBorderlessChanged(hwnd, borderless, flip, 0, 0, 0, 0);
	}

	/**
	 * Records borderless fullscreen state and, when exact-bounds Independent Flip is enabled,
	 * strips lingering Win32 frame/border styles, disables Windows 11 rounded corners and DWM
	 * border halo, and commits the exact monitor rectangle via {@code SetWindowPos(SWP_FRAMECHANGED)}.
	 */
	public static void onBorderlessChanged(long hwnd, boolean borderless, boolean flip,
										   int x, int y, int width, int height) {
		borderlessActive = borderless;
		boolean exact = borderless && flip;
		boolean changed = exact != exactBorderlessActive;
		exactBorderlessActive = exact;
		if (!IS_WINDOWS || hwnd == 0L) {
			return;
		}
		ensureLibrariesLoaded();
		if (exact) {
			try {
				long style = User32.GetWindowLongPtr(null, hwnd, User32.GWL_STYLE);
				long exStyle = User32.GetWindowLongPtr(null, hwnd, User32.GWL_EXSTYLE);
				if (styledHwnd != hwnd) {
					styledHwnd = hwnd;
					savedStyle = style;
					savedExStyle = exStyle;
				}
				long cleanStyle = (style & ~BORDERLESS_STRIP_STYLE)
					| (User32.WS_POPUP & 0xFFFFFFFFL)
					| User32.WS_CLIPSIBLINGS
					| User32.WS_CLIPCHILDREN;
				long cleanExStyle = exStyle & ~BORDERLESS_STRIP_EXSTYLE;
				if (cleanStyle != style) {
					User32.SetWindowLongPtr(null, hwnd, User32.GWL_STYLE, cleanStyle);
				}
				if (cleanExStyle != exStyle) {
					User32.SetWindowLongPtr(null, hwnd, User32.GWL_EXSTYLE, cleanExStyle);
				}
				setDwmIntAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, DWMWCP_DONOTROUND);
				setDwmIntAttribute(hwnd, DWMWA_BORDER_COLOR, DWMWA_COLOR_NONE);
				if (width > 0 && height > 0) {
					User32.SetWindowPos(
						null, hwnd, 0L, x, y, width, height,
						User32.SWP_FRAMECHANGED | User32.SWP_NOZORDER | User32.SWP_NOOWNERZORDER | User32.SWP_NOACTIVATE
					);
				}
				if (changed) {
					LOGGER.info("Borderless fullscreen sized to exact monitor bounds ({}x{} @ {},{}) for Independent Flip",
						width, height, x, y);
				}
			} catch (Throwable t) {
				LOGGER.warn("Could not apply Win32 borderless flip attributes: {}", t.toString());
			}
		} else if (changed || (styledHwnd == hwnd && !borderless)) {
			setDwmIntAttribute(hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, DWMWCP_DEFAULT);
			setDwmIntAttribute(hwnd, DWMWA_BORDER_COLOR, DWMWA_COLOR_DEFAULT);
			// Never restore windowed WS_CAPTION/WS_THICKFRAME styles while still in borderless mode
			// (e.g. toggling borderlessFlipOptimization off live); keep savedStyle until leaving borderless.
			if (styledHwnd == hwnd && !borderless) {
				try {
					long curStyle = User32.GetWindowLongPtr(null, hwnd, User32.GWL_STYLE);
					long curExStyle = User32.GetWindowLongPtr(null, hwnd, User32.GWL_EXSTYLE);
					long restoredStyle = (curStyle & ~(User32.WS_POPUP & 0xFFFFFFFFL)) | (savedStyle & BORDERLESS_STRIP_STYLE);
					long restoredExStyle = curExStyle | (savedExStyle & BORDERLESS_STRIP_EXSTYLE);
					boolean styleChanged = false;
					if (restoredStyle != curStyle) {
						User32.SetWindowLongPtr(null, hwnd, User32.GWL_STYLE, restoredStyle);
						styleChanged = true;
					}
					if (restoredExStyle != curExStyle) {
						User32.SetWindowLongPtr(null, hwnd, User32.GWL_EXSTYLE, restoredExStyle);
						styleChanged = true;
					}
					if (styleChanged) {
						User32.SetWindowPos(
							null, hwnd, 0L, 0, 0, 0, 0,
							User32.SWP_FRAMECHANGED | User32.SWP_NOMOVE | User32.SWP_NOSIZE
								| User32.SWP_NOZORDER | User32.SWP_NOOWNERZORDER | User32.SWP_NOACTIVATE
						);
					}
				} catch (Throwable ignored) {
				}
				styledHwnd = 0L;
			}
		}
	}

	private static void setDwmIntAttribute(long hwnd, int attribute, int value) {
		if (pDwmSetWindowAttribute == 0L) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			IntBuffer buf = stack.ints(value);
			JNI.invokePPI(hwnd, attribute, MemoryUtil.memAddress(buf), 4, pDwmSetWindowAttribute);
		} catch (Throwable ignored) {
		}
	}

	public static boolean isHighResTimerActive() {
		return runtimeEnabled && (highResTimerActive || WAIT_TIMER.isActive());
	}

	public static boolean isHighResWaitTimerActive() {
		return runtimeEnabled && WAIT_TIMER.isActive();
	}

	/** Test in desktop screen coordinates. A minimized or spanning window needs normal monitor selection. */
	static boolean containsWindow(int left, int top, int width, int height, int x, int y, int w, int h) {
		return w > 0 && h > 0 && x >= left && y >= top
			&& (long) x + w <= (long) left + width && (long) y + h <= (long) top + height;
	}

	public static boolean isBorderlessActive() {
		return borderlessActive;
	}

	public static boolean isExactBorderlessActive() {
		return exactBorderlessActive;
	}

	public static String diagnosticsSummary() {
		if (!IS_WINDOWS) {
			return "Non-Windows (native defaults)";
		}
		List<String> parts = new ArrayList<>(4);
		if (isHighResWaitTimerActive()) parts.add("HiResWait");
		else if (runtimeEnabled && highResTimerActive) parts.add("1ms timer");
		if (powerThrottlingOptedOut) parts.add("No-EcoQoS");
		if (exactBorderlessActive) parts.add("Exact Flip");
		if (Win32BufferedRawMouse.isActive()) parts.add("RawMouse");
		return parts.isEmpty() ? "Standard" : String.join(" · ", parts);
	}
}
