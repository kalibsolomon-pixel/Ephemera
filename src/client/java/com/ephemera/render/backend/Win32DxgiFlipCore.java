package com.ephemera.render.backend;

import com.ephemera.core.pacing.VulkanFlipPresent;
import com.ephemera.core.pacing.VulkanSignalPolicy;
import com.ephemera.platform.Win32DisplayRuntime;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.JNI;
import org.lwjgl.system.Library;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.Platform;
import org.lwjgl.system.SharedLibrary;
import org.lwjgl.system.libffi.FFICIF;
import org.lwjgl.system.libffi.LibFFI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared Windows asynchronous DXGI Flip-Model ({@code DXGI_SWAP_EFFECT_FLIP_DISCARD} +
 * {@code DXGI_PRESENT_ALLOW_TEARING}) presentation engine used by both OpenGL and Vulkan on
 * uncapped frames.
 *
 * <p>Owns a {@code WS_DISABLED} borderless child HWND, a same-LUID D3D11 device + Flip-Discard
 * swapchain, a resolution-scaled ring of shared {@code ID3D11Texture2D} surfaces
 * ({@code SHARED | SHARED_NTHANDLE}), a hardware monitored {@code ID3D11Fence} signaled every
 * {@code signalInterval} frames (after {@code Present()}) and on explicit quiesce drains, and a
 * dedicated {@code Ephemera-DxgiPresent} worker thread with a generation-safe quiesce handshake.
 *
 * <p>Uses only LWJGL {@code JNI} and {@code LibFFI} (zero Java 22+ FFM APIs and zero Minecraft
 * version-specific imports) so the exact same core works across Java 21 and Java 25 on all
 * supported Minecraft versions.
 */
public final class Win32DxgiFlipCore {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/Win32Dxgi");

	private static final long WORKER_SPIN_NS = Math.max(0L,
		Integer.getInteger("ephemera.dxgi.workerSpinUs", 100) * 1_000L);
	private static final boolean WORKER_NORMAL_PRIO =
		"normal".equalsIgnoreCase(System.getProperty("ephemera.dxgi.workerPriority"));
	private static final String SIGNAL_BEFORE_PRESENT_PROP = System.getProperty("ephemera.dxgi.signalBeforePresent");
	private static final int SIGNAL_INTERVAL_PROP = Integer.getInteger("ephemera.dxgi.signalInterval", 0);
	private static final boolean FORCE_SIGNAL_SETTINGS = SIGNAL_BEFORE_PRESENT_PROP != null
		|| System.getProperty("ephemera.dxgi.signalInterval") != null
		|| System.getProperty("ephemera.vulkan.dxgiSignalInterval") != null
		|| System.getProperty("ephemera.vulkan.dxgiSignalBeforePresent") != null
		|| !Boolean.parseBoolean(System.getProperty("ephemera.vulkan.dxgiSignalRecovery", "true"));
	private static final int GPU_PRIORITY_PROP = Math.max(-7, Math.min(7,
		Integer.getInteger("ephemera.dxgi.gpuPriority", 0)));
	private static final boolean PRE_INPUT_WAIT =
		!"false".equalsIgnoreCase(System.getProperty("ephemera.dxgi.preInputWait"));
	private static final int RING_SIZE_PROP = Integer.getInteger("ephemera.dxgi.ringSize", 0);
	private static final long BACKPRESSURE_DEADLINE_NS = 1_000_000_000L;
	private static final long QUIESCE_DEADLINE_NS = 1_500_000_000L;
	private static final long CLOCK_JUMP_THRESHOLD_NS = 1_000_000_000L;
	private static final int MAX_CLOCK_JUMP_FORGIVENESS = 2;
	private static final long MAX_PREPARE_SAMPLE_NS = 250_000_000L;
	private static final long WORKER_MAX_PARK_NS = 5_000_000L;
	private static final long PRE_INPUT_SPIN_NS = 2_000_000L;
	private static final long PRE_INPUT_PARK_SLICE_NS = 250_000L;
	private static final long LOW_FPS_ENTER_NS = 2_000_000L; // > 2.0 ms (< 500 FPS) sustained enters low-latency mode
	private static final long LOW_FPS_EXIT_NS = 1_500_000L; // < 1.5 ms (> 666 FPS) sustained exits low-latency mode
	private static final int LOW_FPS_STREAK_THRESHOLD = 8;
	private static final int SWAPCHAIN_BUFFERS_PROP = Integer.getInteger("ephemera.dxgi.swapBuffers", 0);
	private static final Integer MAX_FRAME_LATENCY_PROP = Integer.getInteger("ephemera.dxgi.maxFrameLatency");

	private static final String DUMP_BMP_PATH = System.getProperty(
		"ephemera.dxgi.dumpBmp",
		System.getProperty("ephemera.gl.dxgiDumpBmp")
	);
	private static final int DUMP_BMP_FRAME = Integer.getInteger("ephemera.dxgi.dumpFrame", 1500);

	private static final int WS_CHILD = 0x40000000;
	private static final int WS_DISABLED = 0x08000000;
	private static final int WS_CLIPSIBLINGS = 0x04000000;
	private static final int SW_HIDE = 0;
	private static final int SW_SHOWNA = 8;
	private static final int SWP_NOZORDER = 0x0004;
	private static final int SWP_NOACTIVATE = 0x0010;

	private static final int DXGI_FORMAT_R8G8B8A8_UNORM = 28;
	private static final int DXGI_USAGE_RENDER_TARGET_OUTPUT = 0x20;
	private static final int DXGI_SWAP_EFFECT_FLIP_DISCARD = 4;
	private static final int DXGI_ALPHA_MODE_IGNORE = 3;
	private static final int DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING = 0x800;
	private static final int DXGI_PRESENT_ALLOW_TEARING = 0x200;
	private static final int DXGI_MWA_NO_ALT_ENTER = 2;
	private static final int D3D11_SDK_VERSION = 7;
	private static final int D3D11_BIND_SHADER_RESOURCE = 0x8;
	private static final int D3D11_BIND_RENDER_TARGET = 0x20;
	private static final int D3D11_RESOURCE_MISC_SHARED = 0x2;
	private static final int D3D11_RESOURCE_MISC_SHARED_NTHANDLE = 0x800;
	private static final int DXGI_SHARED_RESOURCE_RW = 0x80000001;

	public static final int PHASE_IDLE = 0;
	public static final int PHASE_VK_WAIT = 1;
	public static final int PHASE_COPY = 2;
	public static final int PHASE_SIGNAL = 3;
	public static final int PHASE_LATENCY = 4;
	public static final int PHASE_PRESENT = 5;

	public static String workerPhaseName(int phase) {
		return switch (phase) {
			case PHASE_IDLE -> "IDLE";
			case PHASE_VK_WAIT -> "VK_WAIT";
			case PHASE_COPY -> "COPY";
			case PHASE_SIGNAL -> "SIGNAL";
			case PHASE_LATENCY -> "LATENCY";
			case PHASE_PRESENT -> "PRESENT";
			default -> "UNKNOWN";
		};
	}

	/** Optional hook run on {@code Ephemera-DxgiPresent} before {@code CopyResource} (e.g., Vulkan timeline wait). */
	@FunctionalInterface
	public interface BeforeCopyHook {
		/** Returns {@code true} once the source shared texture is GPU-ready for D3D11 reading. */
		boolean awaitReady(int slot, long seq, long token, AtomicBoolean stopFlag);

		/**
		 * Overload receiving a worker-thread callback that signals and flushes any prior presented
		 * D3D11 frame if waiting on the source GPU takes longer than one wait slice.
		 */
		default boolean awaitReady(int slot, long seq, long token, AtomicBoolean stopFlag, Runnable flushPendingSignal) {
			return awaitReady(slot, seq, token, stopFlag);
		}
	}

	// Lazy native libraries (loaded once on Windows).
	private static boolean libsChecked;
	private static boolean libsAvailable;
	private static SharedLibrary user32Lib;
	private static SharedLibrary kernel32Lib;
	private static SharedLibrary d3d11Lib;
	private static SharedLibrary dxgiLib;
	private static long pCreateWindowExW;
	private static long pDestroyWindow;
	private static long pShowWindow;
	private static long pSetWindowPos;
	private static long pGetModuleHandleW;
	private static long pCloseHandle;
	private static long pD3D11CreateDevice;
	private static long pCreateDXGIFactory1;

	public static boolean ensureLibraries() {
		if (libsChecked) {
			return libsAvailable;
		}
		libsChecked = true;
		if (Platform.get() != Platform.WINDOWS) {
			return false;
		}
		try {
			user32Lib = Library.loadNative(Win32DxgiFlipCore.class, "user32", "user32");
			kernel32Lib = Library.loadNative(Win32DxgiFlipCore.class, "kernel32", "kernel32");
			d3d11Lib = Library.loadNative(Win32DxgiFlipCore.class, "d3d11", "d3d11");
			dxgiLib = Library.loadNative(Win32DxgiFlipCore.class, "dxgi", "dxgi");
			pCreateWindowExW = user32Lib.getFunctionAddress("CreateWindowExW");
			pDestroyWindow = user32Lib.getFunctionAddress("DestroyWindow");
			pShowWindow = user32Lib.getFunctionAddress("ShowWindow");
			pSetWindowPos = user32Lib.getFunctionAddress("SetWindowPos");
			pGetModuleHandleW = kernel32Lib.getFunctionAddress("GetModuleHandleW");
			pCloseHandle = kernel32Lib.getFunctionAddress("CloseHandle");
			pD3D11CreateDevice = d3d11Lib.getFunctionAddress("D3D11CreateDevice");
			pCreateDXGIFactory1 = dxgiLib.getFunctionAddress("CreateDXGIFactory1");
			libsAvailable = pCreateWindowExW != 0L && pDestroyWindow != 0L && pShowWindow != 0L
				&& pSetWindowPos != 0L && pGetModuleHandleW != 0L && pCloseHandle != 0L
				&& pD3D11CreateDevice != 0L && pCreateDXGIFactory1 != 0L;
		} catch (Throwable t) {
			LOGGER.debug("Windows DXGI interop libraries unavailable: {}", t.toString());
			libsAvailable = false;
		}
		return libsAvailable;
	}

	/** Picks swapchain buffer count scaled by pixel area (6 up to 1440p to absorb DWM bursts, 4 at 4K+). */
	public static int chooseSwapBuffers(int width, int height) {
		if (SWAPCHAIN_BUFFERS_PROP > 0) {
			return Math.max(3, Math.min(8, SWAPCHAIN_BUFFERS_PROP));
		}
		long pixels = (long) Math.max(1, width) * (long) Math.max(1, height);
		return pixels <= 4_000_000L ? 6 : 4;
	}

	/** Chooses ring size based on resolution to keep VRAM usage bounded (~135 MB max even at 1080p/4K). */
	public static int chooseRingSize(int width, int height) {
		if (RING_SIZE_PROP == 4 || RING_SIZE_PROP == 8 || RING_SIZE_PROP == 16) {
			return RING_SIZE_PROP;
		}
		long pixels = (long) width * (long) height;
		if (pixels > 4_000_000L) {
			return 4;
		}
		if (pixels > 2_200_000L) {
			return 8;
		}
		return 16;
	}

	// Instance state (one core per active surface; leaked safely on hung-driver fallback rather than UAF).
	private final String backendTag;
	private final long parentHwnd;
	private final long expectedLuid;
	private final boolean diag;
	private final BeforeCopyHook beforeCopyHook;

	private int width;
	private int height;
	private int ringSize;
	private int ringMask;
	private int swapBufferCount;
	private int signalInterval;
	private int signalMask;
	private final int configuredMaxFrameLatency;
	private final int configuredSignalInterval;
	private final boolean signalBeforePresent;

	private long childHwnd;
	private boolean childVisible;
	private long showAfterSeq = Long.MAX_VALUE;

	private long d3dDevice;
	private long d3dDevice5;
	private long d3dContext;
	private long d3dContext4;
	private long dxgiDevice1;
	private long dxgiFactory5;
	private long dxgiSwapChain;
	private long dxgiBackBuffer;
	private long[] d3dSharedTex;
	private long[] d3dSharedHandles;
	private long d3dDxDoneFence;

	private long pCtxSignal;
	private long pCtxCopyRes;
	private long pCtxFlush;
	private long pSwapPresent;
	private long pFenceGetCompletedValue;
	private long pSetMaxFrameLatency;
	private final AtomicInteger desiredMaxLatency = new AtomicInteger(0);
	private volatile int appliedMaxLatency;
	private volatile boolean dynamicVulkanLatency;
	private volatile boolean vulkanLatencyChangeFailed;
	private int stalledDepth, stalledLimit, stalledLatency, stalledTarget;
	private int appliedGpuPriority;
	private boolean gpuPriorityVerified;

	// SPSC ring & quiesce handshake between render thread and Ephemera-DxgiPresent
	private int[] queueSlots;
	private long[] queueSeqs;
	private long[] queueTokens;
	private final AtomicLong enqueuedSeq = new AtomicLong(0L);
	private final AtomicLong presentedSeq = new AtomicLong(0L);
	private final AtomicLong flushedSignaledSeq = new AtomicLong(0L);
	private final AtomicLong quiesceTarget = new AtomicLong(0L);
	private final AtomicLong quiesceAck = new AtomicLong(0L);
	// Worker-thread-only D3D11 fence tracking for flushing pending signals during long beforeCopyHook waits.
	private long workerPresentedSeq;
	private long workerLastSignaled;
	private volatile long pairedSignals;
	private boolean workerSignalNeedsFlush;
	private static final int FAIL_NONE = 0;
	private static final int FAIL_FATAL = 1;
	private static final int FAIL_BEFORE_COPY = 2;
	private static final int FAIL_QUIESCE_TIMEOUT = 3;
	private final AtomicBoolean workerParked = new AtomicBoolean(false);
	private final AtomicBoolean workerStop = new AtomicBoolean(false);
	private final AtomicBoolean workerFailed = new AtomicBoolean(false);
	private final AtomicInteger failureKind = new AtomicInteger(FAIL_NONE);
	private volatile String failureReason;
	private boolean reportedFailure;
	private Thread workerThread;
	private long lastPrepareNs;
	private long cachedCompletedFence;
	private int lowFpsStreak;
	private int highFpsStreak;
	private volatile boolean lowFpsMode;
	private boolean bmpDumped;

	// Worker live-phase telemetry (written only by Ephemera-DxgiPresent; sampled by render thread ONLY during >= 2 ms waits)
	private volatile int workerPhase = PHASE_IDLE;
	private volatile long workerPhaseStartNs;
	private volatile long workerActiveSeq;
	// Render-thread-only peak worker phase observed during the latest wait (>= 2 ms)
	private int lastWaitStallPhase = -1;
	private long lastWaitStallNs;
	private long lastWaitStallSeq;
	private volatile VulkanFlipPresent.SlowPresent slowPresent;
	public VulkanFlipPresent.SlowPresent slowPresent() { return slowPresent; }

	// Diagnostics
	private final AtomicLong diagDxTotNs = new AtomicLong(0L);
	private final AtomicLong diagDxWaitNs = new AtomicLong(0L);
	private final AtomicLong diagDxCopyNs = new AtomicLong(0L);
	private final AtomicLong diagDxPresNs = new AtomicLong(0L);
	private final AtomicLong diagDxFrames = new AtomicLong(0L);
	private final AtomicLong diagBusyFrames = new AtomicLong();
	private final AtomicLong diagBusyRetries = new AtomicLong();
	private final AtomicLong diagBusyPresentNs = new AtomicLong();
	private final AtomicLong diagBusyGapFour = new AtomicLong();

	public Win32DxgiFlipCore(String backendTag, long parentHwnd, long expectedLuid,
			int width, int height, boolean diag, BeforeCopyHook beforeCopyHook) {
		this(backendTag, parentHwnd, expectedLuid, width, height, diag, beforeCopyHook, 6, 0, false);
	}

	public Win32DxgiFlipCore(String backendTag, long parentHwnd, long expectedLuid,
			int width, int height, boolean diag, BeforeCopyHook beforeCopyHook,
			int defaultMaxFrameLatency, int defaultSignalInterval, boolean defaultSignalBeforePresent) {
		this.backendTag = backendTag;
		this.parentHwnd = parentHwnd;
		this.expectedLuid = expectedLuid;
		this.diag = diag;
		this.beforeCopyHook = beforeCopyHook;
		int lat = MAX_FRAME_LATENCY_PROP != null ? MAX_FRAME_LATENCY_PROP : defaultMaxFrameLatency;
		this.configuredMaxFrameLatency = Math.max(0, Math.min(16, lat));
		this.configuredSignalInterval = SIGNAL_INTERVAL_PROP > 0 ? SIGNAL_INTERVAL_PROP : defaultSignalInterval;
		this.signalBeforePresent = SIGNAL_BEFORE_PRESENT_PROP != null
			? "true".equalsIgnoreCase(SIGNAL_BEFORE_PRESENT_PROP)
			: defaultSignalBeforePresent;
		init(width, height);
	}

	private void init(int w, int h) {
		if (!ensureLibraries()) {
			throw new IllegalStateException("Win32 DXGI libraries unavailable");
		}
		this.width = w;
		this.height = h;
		this.ringSize = chooseRingSize(w, h);
		this.ringMask = ringSize - 1;
		this.swapBufferCount = chooseSwapBuffers(w, h);
		int defaultSigInt = ringSize >= 16 ? 4 : (ringSize >= 8 ? 2 : 1);
		int sigInt = (configuredSignalInterval == 1 || configuredSignalInterval == 2
				|| configuredSignalInterval == 4 || configuredSignalInterval == 8)
			? Math.min(configuredSignalInterval, ringSize >> 1)
			: defaultSigInt;
		this.signalInterval = Math.max(1, sigInt);
		this.signalMask = this.signalInterval - 1;
		this.d3dSharedTex = new long[ringSize];
		this.d3dSharedHandles = new long[ringSize];
		this.queueSlots = new int[ringSize];
		this.queueSeqs = new long[ringSize];
		this.queueTokens = new long[ringSize];

		try (MemoryStack stack = MemoryStack.stackPush()) {
			long iidFactory1 = makeGuid(stack, 0x770aae78, 0xf26f, 0x4dba, 0xa8, 0x29, 0x25, 0x3c, 0x83, 0xd1, 0xb3, 0x87);
			long iidFactory5 = makeGuid(stack, 0x7632e1f5, 0xee65, 0x4dca, 0x87, 0xfd, 0x84, 0xcd, 0x75, 0xf8, 0x83, 0x8d);
			long iidDev5 = makeGuid(stack, 0x8ffde202, 0xa0e7, 0x45df, 0x9e, 0x01, 0xe8, 0x37, 0x80, 0x1b, 0x5e, 0xa0);
			long iidCtx4 = makeGuid(stack, 0x917600da, 0xf58c, 0x4c33, 0x98, 0xd8, 0x3e, 0x15, 0xb3, 0x90, 0xfa, 0x24);
			long iidFence = makeGuid(stack, 0xaffde9d1, 0x1df7, 0x4bb7, 0x8a, 0x34, 0x0f, 0x46, 0x25, 0x1d, 0xab, 0x80);

			PointerBuffer pp = stack.callocPointer(1);
			int hr = JNI.callPPI(iidFactory1, MemoryUtil.memAddress(pp), pCreateDXGIFactory1);
			if (hr < 0) throw new IllegalStateException("CreateDXGIFactory1 hr=0x" + Integer.toHexString(hr));
			long factory1 = pp.get(0);
			long matchedAdapter = 0L;
			try {
				hr = JNI.callPPPI(factory1, iidFactory5, MemoryUtil.memAddress(pp), vtbl(factory1, 0));
				if (hr < 0) throw new IllegalStateException("QI IDXGIFactory5 hr=0x" + Integer.toHexString(hr));
				dxgiFactory5 = pp.get(0);

				IntBuffer allowTear = stack.ints(0);
				hr = JNI.callPPI(dxgiFactory5, 0, MemoryUtil.memAddress(allowTear), 4, vtbl(dxgiFactory5, 28));
				if (hr < 0 || allowTear.get(0) == 0) {
					throw new IllegalStateException("DXGI_FEATURE_PRESENT_ALLOW_TEARING unsupported");
				}

				ByteBuffer adapterDesc = stack.calloc(304);
				for (int idx = 0; idx < 16; idx++) {
					hr = JNI.callPPI(factory1, idx, MemoryUtil.memAddress(pp), vtbl(factory1, 12)); // EnumAdapters1
					if (hr < 0) break;
					long cand = pp.get(0);
					int dhr = JNI.callPPI(cand, MemoryUtil.memAddress(adapterDesc), vtbl(cand, 8)); // GetDesc
					if (dhr >= 0 && adapterDesc.getLong(296) == expectedLuid) {
						matchedAdapter = cand;
						break;
					}
					comRelease(cand);
				}
				if (matchedAdapter == 0L) {
					throw new IllegalStateException("No DXGI adapter matched LUID=0x" + Long.toHexString(expectedLuid));
				}
			} finally {
				comRelease(factory1);
			}

			try {
				PointerBuffer ppDev = stack.callocPointer(1);
				PointerBuffer ppCtx = stack.callocPointer(1);
				IntBuffer pFl = stack.ints(0);
				// Keep flags = 0 (not SINGLETHREADED) so driver-threaded Present() remains active.
				hr = ffiD3D11CreateDevice(stack, matchedAdapter, 0, 0L, 0, 0L, 0, D3D11_SDK_VERSION,
					MemoryUtil.memAddress(ppDev), MemoryUtil.memAddress(pFl), MemoryUtil.memAddress(ppCtx));
				if (hr < 0) throw new IllegalStateException("D3D11CreateDevice hr=0x" + Integer.toHexString(hr));
				d3dDevice = ppDev.get(0);
				d3dContext = ppCtx.get(0);
			} finally {
				comRelease(matchedAdapter);
			}

			hr = JNI.callPPPI(d3dDevice, iidDev5, MemoryUtil.memAddress(pp), vtbl(d3dDevice, 0));
			if (hr < 0) throw new IllegalStateException("QI ID3D11Device5 hr=0x" + Integer.toHexString(hr));
			d3dDevice5 = pp.get(0);

			hr = JNI.callPPPI(d3dContext, iidCtx4, MemoryUtil.memAddress(pp), vtbl(d3dContext, 0));
			if (hr < 0) throw new IllegalStateException("QI ID3D11DeviceContext4 hr=0x" + Integer.toHexString(hr));
			d3dContext4 = pp.get(0);

			long iidDxgiDev1 = makeGuid(stack, 0x77db970f, 0x6276, 0x48ba, 0xba, 0x28, 0x07, 0x01, 0x43, 0xb4, 0x39, 0x2c);
			int lhr = JNI.callPPPI(d3dDevice, iidDxgiDev1, MemoryUtil.memAddress(pp), vtbl(d3dDevice, 0));
			if (lhr >= 0 && pp.get(0) != 0L) {
				dxgiDevice1 = pp.get(0);
				if (configuredMaxFrameLatency > 0) {
					// IDXGIDevice1::SetMaximumFrameLatency (vtable slot 12)
					pSetMaxFrameLatency = vtbl(dxgiDevice1, 12);
					int latHr = JNI.callPI(dxgiDevice1, configuredMaxFrameLatency, pSetMaxFrameLatency);
					if (latHr >= 0) {
						appliedMaxLatency = configuredMaxFrameLatency;
						desiredMaxLatency.set(configuredMaxFrameLatency);
					} else {
						LOGGER.debug("IDXGIDevice1::SetMaximumFrameLatency({}) failed hr=0x{}",
							configuredMaxFrameLatency, Integer.toHexString(latHr));
					}
				}
				if (GPU_PRIORITY_PROP != 0) {
					// IDXGIDevice::SetGPUThreadPriority (slot 10) / GetGPUThreadPriority (slot 11)
					int setHr = JNI.callPI(dxgiDevice1, GPU_PRIORITY_PROP, vtbl(dxgiDevice1, 10));
					if (setHr >= 0) {
						IntBuffer pActual = stack.ints(0);
						int getHr = JNI.callPPI(dxgiDevice1, MemoryUtil.memAddress(pActual), vtbl(dxgiDevice1, 11));
						if (getHr >= 0) {
							appliedGpuPriority = pActual.get(0);
							gpuPriorityVerified = true;
						}
					} else {
						LOGGER.debug("IDXGIDevice::SetGPUThreadPriority({}) unavailable hr=0x{}",
							GPU_PRIORITY_PROP, Integer.toHexString(setHr));
					}
				}
			}

			// Child HWND starts hidden; shown on render thread only after first Present() completes (zero flash).
			long hInst = JNI.callPP(0L, pGetModuleHandleW);
			ByteBuffer cls = stack.UTF16("STATIC", true);
			ByteBuffer title = stack.UTF16("", true);
			childHwnd = ffiCreateWindowExW(stack, 0, MemoryUtil.memAddress(cls), MemoryUtil.memAddress(title),
				WS_CHILD | WS_DISABLED | WS_CLIPSIBLINGS,
				0, 0, w, h, parentHwnd, 0L, hInst, 0L);
			if (childHwnd == 0L) throw new IllegalStateException("CreateWindowExW child failed");
			childVisible = false;

			ByteBuffer scDesc = stack.calloc(48);
			scDesc.putInt(0, w);
			scDesc.putInt(4, h);
			scDesc.putInt(8, DXGI_FORMAT_R8G8B8A8_UNORM);
			scDesc.putInt(16, 1); // SampleDesc.Count
			scDesc.putInt(24, DXGI_USAGE_RENDER_TARGET_OUTPUT);
			scDesc.putInt(28, swapBufferCount);
			scDesc.putInt(32, 0); // DXGI_SCALING_STRETCH
			scDesc.putInt(36, DXGI_SWAP_EFFECT_FLIP_DISCARD);
			scDesc.putInt(40, DXGI_ALPHA_MODE_IGNORE);
			scDesc.putInt(44, DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING);

			hr = ffiCreateSwapChainForHwnd(stack, dxgiFactory5, d3dDevice, childHwnd,
				MemoryUtil.memAddress(scDesc), 0L, 0L, MemoryUtil.memAddress(pp));
			if (hr < 0) throw new IllegalStateException("CreateSwapChainForHwnd hr=0x" + Integer.toHexString(hr));
			dxgiSwapChain = pp.get(0);
			JNI.callPPI(dxgiFactory5, childHwnd, DXGI_MWA_NO_ALT_ENTER, vtbl(dxgiFactory5, 8));

			hr = ffiCreateFence(stack, d3dDevice5, 0L, 0, iidFence, MemoryUtil.memAddress(pp));
			if (hr < 0) throw new IllegalStateException("CreateFence dxDone hr=0x" + Integer.toHexString(hr));
			d3dDxDoneFence = pp.get(0);

			createSizedTextures(stack, w, h);

			pCtxCopyRes = vtbl(d3dContext4, 47);
			pCtxFlush = vtbl(d3dContext4, 111);
			pCtxSignal = vtbl(d3dContext4, 147);
			pSwapPresent = vtbl(dxgiSwapChain, 8);
			pFenceGetCompletedValue = vtbl(d3dDxDoneFence, 8);

			Thread t = new Thread(this::workerLoop, "Ephemera-DxgiPresent");
			t.setDaemon(true);
			t.setPriority(WORKER_NORMAL_PRIO ? Thread.NORM_PRIORITY : Thread.MAX_PRIORITY);
			workerThread = t;
			t.start();
		} catch (Throwable t) {
			destroy();
			if (t instanceof RuntimeException re) throw re;
			throw new IllegalStateException(t);
		}
	}

	private void createSizedTextures(MemoryStack stack, int w, int h) {
		long iidTex2D = makeGuid(stack, 0x6f15aaf2, 0xd208, 0x4e89, 0x9a, 0xb4, 0x48, 0x95, 0x35, 0xd3, 0x4f, 0x9c);
		long iidRes1 = makeGuid(stack, 0x30961379, 0x4609, 0x4a41, 0x99, 0x8e, 0x54, 0xfe, 0x56, 0x7e, 0xe0, 0xc1);
		PointerBuffer pp = stack.callocPointer(1);

		int hr = JNI.callPPPI(dxgiSwapChain, 0, iidTex2D, MemoryUtil.memAddress(pp), vtbl(dxgiSwapChain, 9));
		if (hr < 0) throw new IllegalStateException("SwapChain.GetBuffer hr=0x" + Integer.toHexString(hr));
		dxgiBackBuffer = pp.get(0);

		ByteBuffer texDesc = stack.calloc(44);
		texDesc.putInt(0, w);
		texDesc.putInt(4, h);
		texDesc.putInt(8, 1); // MipLevels
		texDesc.putInt(12, 1); // ArraySize
		texDesc.putInt(16, DXGI_FORMAT_R8G8B8A8_UNORM);
		texDesc.putInt(20, 1); // SampleDesc.Count
		texDesc.putInt(28, 0); // D3D11_USAGE_DEFAULT
		texDesc.putInt(32, D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET);
		texDesc.putInt(40, D3D11_RESOURCE_MISC_SHARED | D3D11_RESOURCE_MISC_SHARED_NTHANDLE);

		PointerBuffer pHandle = stack.callocPointer(1);
		for (int i = 0; i < ringSize; i++) {
			hr = JNI.callPPPPI(d3dDevice, MemoryUtil.memAddress(texDesc), 0L, MemoryUtil.memAddress(pp), vtbl(d3dDevice, 5));
			if (hr < 0) throw new IllegalStateException("CreateTexture2D[" + i + "] hr=0x" + Integer.toHexString(hr));
			d3dSharedTex[i] = pp.get(0);

			hr = JNI.callPPPI(d3dSharedTex[i], iidRes1, MemoryUtil.memAddress(pp), vtbl(d3dSharedTex[i], 0));
			if (hr < 0) throw new IllegalStateException("QI IDXGIResource1 hr=0x" + Integer.toHexString(hr));
			long res1 = pp.get(0);
			try {
				hr = ffiCreateSharedHandle(stack, res1, vtbl(res1, 13), 0L, DXGI_SHARED_RESOURCE_RW, 0L, MemoryUtil.memAddress(pHandle));
				if (hr < 0) throw new IllegalStateException("CreateSharedHandle tex[" + i + "] hr=0x" + Integer.toHexString(hr));
			} finally {
				comRelease(res1);
			}
			d3dSharedHandles[i] = pHandle.get(0);
		}
	}

	private void releaseSizedTextures() {
		if (d3dSharedTex != null) {
			for (int i = 0; i < d3dSharedTex.length; i++) {
				comRelease(d3dSharedTex[i]);
				d3dSharedTex[i] = 0L;
				if (d3dSharedHandles[i] != 0L && pCloseHandle != 0L) {
					JNI.callPI(d3dSharedHandles[i], pCloseHandle);
					d3dSharedHandles[i] = 0L;
				}
			}
		}
		comRelease(dxgiBackBuffer);
		dxgiBackBuffer = 0L;
	}

	public int width() { return width; }
	public int height() { return height; }
	public static boolean preInputWaitEnabled() { return PRE_INPUT_WAIT; }
	public int ringSize() { return ringSize; }
	public int ringMask() { return ringMask; }
	public int signalInterval() { return signalInterval; }
	public long pairedSignals() { return pairedSignals; }
	public int configuredMaxFrameLatency() { return configuredMaxFrameLatency; }
	/** The Vulkan render thread requests a limit. Only the presentation worker changes D3D state. */
	void updateVulkanFrameLatency(int maxQueued) {
		if (MAX_FRAME_LATENCY_PROP != null || appliedMaxLatency <= 0 || vulkanLatencyChangeFailed) return;
		if (!dynamicVulkanLatency) dynamicVulkanLatency = true;
		int target = lowFpsMode || maxQueued < 3 ? 2 : 3;
		if (desiredMaxLatency.get() != target) desiredMaxLatency.set(target);
	}

	public boolean signalBeforePresent() { return signalBeforePresent; }
	public int appliedGpuPriority() { return appliedGpuPriority; }
	public boolean gpuPriorityVerified() { return gpuPriorityVerified; }
	public long sharedHandle(int slot) { return d3dSharedHandles[slot]; }
	public boolean hasFailed() { return workerFailed.get(); }
	/** True iff the core failed solely due to a beforeCopyHook rejection or quiesce timeout (no D3D11/DXGI error). */
	public boolean failedOnlyFromBeforeCopyOrQuiesceTimeout() {
		int k = failureKind.get();
		return workerFailed.get() && (k == FAIL_BEFORE_COPY || k == FAIL_QUIESCE_TIMEOUT);
	}
	public String failureReason() { return failureReason; }

	/** Render thread only, before releasing COM handles. Never use the immediate context here. */
	void reportFailure(String source) {
		if (reportedFailure || d3dDevice == 0L) return;
		reportedFailure = true;
		int reason = JNI.callPI(d3dDevice, vtbl(d3dDevice, 39)); // ID3D11Device::GetDeviceRemovedReason
		LOGGER.warn("DXGI {} {} ({}), removal HRESULT=0x{}, phase={}, workerSeq={}, enqueued={}, presented={}, fence={}",
			backendTag, source, failureReason, Integer.toHexString(reason), workerPhaseName(workerPhase),
			workerActiveSeq, enqueuedSeq.get(), presentedSeq.get(), completedD3dFence());
	}
	public long presentedSeq() { return presentedSeq.get(); }
	/** Highest sequence whose {@code d3dDxDoneFence} signal has been submitted/flushed to WDDM. */
	public long flushedSignaledSeq() { return flushedSignaledSeq.get(); }
	public long enqueuedSeq() { return enqueuedSeq.get(); }
	public long cachedCompletedFence() { return cachedCompletedFence; }
	public int stalledDepth() { return stalledDepth; }
	public int stalledLimit() { return stalledLimit; }
	public int stalledLatency() { return stalledLatency; }
	public int stalledTarget() { return stalledTarget; }
	public int lastWaitStallPhase() { return lastWaitStallPhase; }
	public long lastWaitStallNs() { return lastWaitStallNs; }
	public long lastWaitStallSeq() { return lastWaitStallSeq; }
	public boolean isChildVisible() { return childVisible; }
	public boolean isLowFpsMode() { return lowFpsMode; }

	/** Minimum completed D3D11 fence value for slot reuse. An odd Vulkan copy paired with
	 * its successor cannot pass this threshold until that later signal (or a drain) completes.
	 * No code waits for equality, and the mask stays fixed for the entire generation. */
	public long coveringFenceFor(long prevSeq) {
		if (prevSeq <= 0L) return 0L;
		return (prevSeq + signalMask) & ~((long) signalMask);
	}

	/** Reads D3D11 fence completed value; returns -1L on device removal ({@code UINT64_MAX}). */
	public long completedD3dFence() {
		if (pFenceGetCompletedValue == 0L || d3dDxDoneFence == 0L) return 0L;
		long done = JNI.callPP(d3dDxDoneFence, pFenceGetCompletedValue);
		if (done > cachedCompletedFence) {
			cachedCompletedFence = done;
		}
		return done;
	}

	/**
	 * Render thread: zero-JNI fast check returning {@code true} when queue depth is within
	 * {@code maxQueued} and {@code prevSeq}'s covering fence is already known complete.
	 */
	public boolean isSlotImmediatelyReady(long seq, long prevSeq, int maxQueued) {
		if (workerFailed.get()) {
			return true;
		}
		int effMaxQ = lowFpsMode ? Math.min(2, maxQueued) : maxQueued;
		long pres = presentedSeq.get();
		if ((seq - pres) > effMaxQ) {
			return false;
		}
		long neededFence = coveringFenceFor(prevSeq);
		return neededFence <= 0L || (pres >= neededFence && cachedCompletedFence >= neededFence);
	}

	/** Disarms any pending deferred child-window show (call whenever native presentation takes over). */
	public void disarmDeferredShow() {
		showAfterSeq = Long.MAX_VALUE;
	}

	/** Arms showing the child HWND once {@code seq} has actually been presented (eliminates stale flash). */
	public void armShowAfter(long seq) {
		if (!childVisible && showAfterSeq == Long.MAX_VALUE) {
			showAfterSeq = seq;
		}
	}

	/** Render thread: applies deferred {@code ShowWindow(SW_SHOWNA)} once the first new frame is presented. */
	public void syncChildVisibility() {
		if (!childVisible && presentedSeq.get() >= showAfterSeq) {
			showChildNow(true);
		}
	}

	public void showChildNow(boolean show) {
		if (childHwnd != 0L && pShowWindow != 0L) {
			if (show) {
				showAfterSeq = Long.MAX_VALUE;
			} else {
				showAfterSeq = Long.MAX_VALUE;
			}
			if (childVisible != show) {
				JNI.callPI(childHwnd, show ? SW_SHOWNA : SW_HIDE, pShowWindow);
				childVisible = show;
			}
		}
	}

	/**
	 * Render thread: waits with a bounded 1 s deadline until queue depth is within {@code maxQueued}
	 * and D3D11 has retired the covering fence for {@code prevSeq}. Detects worker failure and
	 * {@code UINT64_MAX} (-1L) device removal immediately.
	 */
	public boolean awaitSlotReady(long seq, long prevSeq, int maxQueued, Runnable onSpin) {
		return awaitSlotReady(seq, prevSeq, maxQueued, onSpin, true);
	}

	private void setWorkerPhase(int phase, long seq) {
		workerPhaseStartNs = System.nanoTime();
		workerActiveSeq = seq;
		workerPhase = phase;
	}

	private void resetWaitStallSnapshot() {
		lastWaitStallPhase = -1;
		lastWaitStallNs = 0L;
		lastWaitStallSeq = 0L;
	}

	private void sampleWorkerPhaseDuringStall(long nowNs) {
		int phase = workerPhase;
		long pSeq = workerActiveSeq;
		long pStart = workerPhaseStartNs;
		long elapsed = (pStart != 0L && nowNs >= pStart) ? (nowNs - pStart) : 0L;
		if (lastWaitStallPhase < 0 || elapsed >= lastWaitStallNs) {
			lastWaitStallPhase = phase;
			lastWaitStallNs = elapsed;
			lastWaitStallSeq = pSeq;
		}
	}

	/**
	 * Render thread: non-fatal bounded pre-input backpressure wait run before {@code pollEvents()},
	 * game-clock advance, and mouse movement so copy-queue stalls never make aim/animation timestamps
	 * stale. Never mutates {@code lastPrepareNs}, {@code lowFpsMode}, or {@code workerFailed}.
	 *
	 * @return elapsed wait in nanoseconds ({@code 0L} when already ready)
	 */
	public long awaitSlotBeforeInput(long seq, long prevSeq, int maxQueued, Runnable onSpin, long maxWaitNs) {
		resetWaitStallSnapshot();
		if (workerFailed.get()) {
			return 0L;
		}
		int effMaxQ = lowFpsMode ? Math.min(2, maxQueued) : maxQueued;
		long neededFence = coveringFenceFor(prevSeq);
		long pres = presentedSeq.get();
		boolean queueOk = (seq - pres) <= effMaxQ;
		boolean slotOk = neededFence <= 0L
			|| (pres >= neededFence && (cachedCompletedFence >= neededFence || completedD3dFence() >= neededFence));
		if (queueOk && slotOk) {
			return 0L;
		}
		long startNs = System.nanoTime();
		long lastCheckNs = startNs;
		long accountedNs = 0L;
		int spins = 0;
		while (true) {
			if (workerFailed.get()) {
				return Math.max(0L, System.nanoTime() - startNs);
			}
			pres = presentedSeq.get();
			queueOk = (seq - pres) <= effMaxQ;
			slotOk = true;
			if (neededFence > 0L) {
				if (pres < neededFence) {
					slotOk = false;
				} else if (cachedCompletedFence < neededFence) {
					if (queueOk || (spins & 3) == 0) {
						long done = completedD3dFence();
						if (done == -1L) {
							// Leave authoritative device-removal failure reporting to prepareFrame/tryBlitAndQueue.
							return Math.max(0L, System.nanoTime() - startNs);
						}
						if (done < neededFence) {
							slotOk = false;
						}
					} else {
						slotOk = false;
					}
				}
			}
			if (queueOk && slotOk) {
				return Math.max(0L, System.nanoTime() - startNs);
			}
			if (onSpin != null && (spins & 63) == 0) {
				onSpin.run();
			}
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			if ((++spins & 63) == 0) {
				long nowCheck = System.nanoTime();
				long step = Math.max(0L, nowCheck - lastCheckNs);
				lastCheckNs = nowCheck;
				accountedNs += Math.min(step, 10_000_000L);
				if (accountedNs >= PRE_INPUT_SPIN_NS) {
					sampleWorkerPhaseDuringStall(nowCheck);
				}
				if (accountedNs >= maxWaitNs) {
					return Math.max(0L, nowCheck - startNs);
				}
				if (accountedNs >= PRE_INPUT_SPIN_NS) {
					long remaining = maxWaitNs - accountedNs;
					Win32DisplayRuntime.parkNanos(Math.min(PRE_INPUT_PARK_SLICE_NS, remaining));
				}
			}
		}
	}

	/**
	 * Render thread: brief non-fatal drain used on transient menu/loading/disconnect/unfocused frames
	 * under sticky DXGI ownership so the just-rendered screen appears immediately without waiting
	 * for another tick to poll completion. Timeout is harmless and never marks the worker failed.
	 */
	public boolean drainPresentedBriefly(long targetSeq, long maxWaitNs) {
		if (workerFailed.get() || targetSeq <= 0L) {
			return false;
		}
		if (presentedSeq.get() >= targetSeq) {
			syncChildVisibility();
			return true;
		}
		Thread t = workerThread;
		if (t != null && workerParked.get()) {
			LockSupport.unpark(t);
		}
		long deadline = System.nanoTime() + Math.max(0L, maxWaitNs);
		int spins = 0;
		while (presentedSeq.get() < targetSeq) {
			if (workerFailed.get()) {
				return false;
			}
			long now = System.nanoTime();
			if (now >= deadline) {
				syncChildVisibility();
				return false;
			}
			if ((++spins & 63) == 0) {
				if (workerParked.get() && t != null) {
					LockSupport.unpark(t);
				}
				if (deadline - now > 1_000_000L) {
					Win32DisplayRuntime.parkNanos(250_000L);
				}
			} else {
				Thread.onSpinWait();
			}
		}
		syncChildVisibility();
		return true;
	}

	/**
	 * Render thread: waits with a bounded 1 s deadline until queue depth is within {@code maxQueued}
	 * and D3D11 has retired the covering fence for {@code prevSeq}. Detects worker failure and
	 * {@code UINT64_MAX} (-1L) device removal immediately.
	 */
	public boolean awaitSlotReady(long seq, long prevSeq, int maxQueued, Runnable onSpin, boolean updateCadence) {
		resetWaitStallSnapshot();
		long now = System.nanoTime();
		if (updateCadence) {
			if (lastPrepareNs != 0L) {
				long delta = now - lastPrepareNs;
				if (delta > 0L && delta <= MAX_PREPARE_SAMPLE_NS) {
					if (!lowFpsMode) {
						if (delta > LOW_FPS_ENTER_NS) {
							if (++lowFpsStreak >= LOW_FPS_STREAK_THRESHOLD) {
								lowFpsMode = true;
								highFpsStreak = 0;
								if (!dynamicVulkanLatency && configuredMaxFrameLatency > 0) {
									desiredMaxLatency.set(Math.min(2, configuredMaxFrameLatency));
								}
							}
						} else {
							lowFpsStreak = 0;
						}
					} else {
						if (delta < LOW_FPS_EXIT_NS) {
							if (++highFpsStreak >= LOW_FPS_STREAK_THRESHOLD) {
								lowFpsMode = false;
								lowFpsStreak = 0;
								if (!dynamicVulkanLatency && configuredMaxFrameLatency > 0) {
									desiredMaxLatency.set(configuredMaxFrameLatency);
								}
							}
						} else {
							highFpsStreak = 0;
						}
					}
				}
			}
			lastPrepareNs = now;
		}
		int effMaxQ = lowFpsMode ? Math.min(2, maxQueued) : maxQueued;
		long neededFence = coveringFenceFor(prevSeq);
		long lastCheckNs = now;
		long accountedNs = 0L;
		int clockJumps = 0;
		int spins = 0;
		while (true) {
			if (workerFailed.get()) {
				return false;
			}
			long pres = presentedSeq.get();
			boolean queueOk = (seq - pres) <= effMaxQ;
			boolean slotOk = true;
			if (neededFence > 0L) {
				if (pres < neededFence) {
					slotOk = false;
				} else if (cachedCompletedFence < neededFence) {
					if (queueOk || (spins & 3) == 0) {
						long done = completedD3dFence();
						if (done == -1L) {
							markFailed("ID3D11Fence::GetCompletedValue returned UINT64_MAX (device removed)");
							return false;
						}
						if (done < neededFence) {
							slotOk = false;
						}
					} else {
						slotOk = false;
					}
				}
			}
			if (queueOk && slotOk) {
				return true;
			}
			if (onSpin != null && (spins & 63) == 0) {
				onSpin.run();
			}
			// Grouped PAUSE lowers P-core spin power and SMT contention (<0.6 us poll cadence).
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			Thread.onSpinWait();
			if ((++spins & 511) == 0) {
				long nowCheck = System.nanoTime();
				long step = Math.max(0L, nowCheck - lastCheckNs);
				lastCheckNs = nowCheck;
				if (step > CLOCK_JUMP_THRESHOLD_NS && clockJumps < MAX_CLOCK_JUMP_FORGIVENESS) {
					clockJumps++;
					accountedNs += 250_000L;
				} else {
					accountedNs += step;
				}
				if (accountedNs > BACKPRESSURE_DEADLINE_NS) {
					markFailed("Render thread backpressure wait exceeded 1s (seq=" + seq + " pres=" + pres
						+ " needed=" + neededFence + " completed=" + completedD3dFence()
						+ " phase=" + workerPhaseName(workerPhase) + " workerSeq=" + workerActiveSeq
						+ " latency=" + appliedMaxLatency + " maxQ=" + effMaxQ + ")");
					return false;
				}
				if (accountedNs > 2_000_000L) {
					if (lastWaitStallPhase < 0) {
						stalledDepth = (int) (seq - pres);
						stalledLimit = effMaxQ;
						stalledLatency = appliedMaxLatency;
						stalledTarget = desiredMaxLatency.get();
					}
					sampleWorkerPhaseDuringStall(nowCheck);
					Win32DisplayRuntime.parkNanos(250_000L);
				}
			}
		}
	}

	/** Render thread: publishes a completed/ready slot to {@code Ephemera-DxgiPresent} with full volatile ordering. */
	public void enqueue(int slot, long seq, long token) {
		int qIdx = (int) ((seq - 1L) & ringMask);
		queueSlots[qIdx] = slot;
		queueSeqs[qIdx] = seq;
		queueTokens[qIdx] = token;
		// Full volatile write before reading workerParked eliminates StoreLoad lost-wakeup risk.
		enqueuedSeq.set(seq);
		if (workerParked.get()) {
			Thread t = workerThread;
			if (t != null) {
				LockSupport.unpark(t);
			}
		}
	}

	/**
	 * Render thread: explicit quiesce handshake. Guarantees {@code Ephemera-DxgiPresent} has
	 * presented every frame through {@code targetSeq}, signaled and flushed {@code d3dDxDoneFence}
	 * to {@code targetSeq}, confirmed GPU fence completion through {@code targetSeq}, and stopped
	 * touching any D3D11/DXGI objects.
	 */
	public boolean quiesceAndDrain(long targetSeq) {
		if (workerFailed.get()) {
			return false;
		}
		if (targetSeq <= 0L) {
			return true;
		}
		quiesceTarget.set(targetSeq);
		Thread t = workerThread;
		if (t != null) {
			LockSupport.unpark(t);
		}
		long lastCheckNs = System.nanoTime();
		long accountedNs = 0L;
		int clockJumps = 0;
		int spins = 0;
		while (true) {
			if (workerFailed.get()) {
				return false;
			}
			long done = completedD3dFence();
			if (done == -1L) {
				markFailed("Device removed during quiesceAndDrain");
				return false;
			}
			if (quiesceAck.get() >= targetSeq && presentedSeq.get() >= targetSeq && done >= targetSeq) {
				return true;
			}
			if ((++spins & 63) == 0) {
				long nowCheck = System.nanoTime();
				long step = Math.max(0L, nowCheck - lastCheckNs);
				lastCheckNs = nowCheck;
				if (step > CLOCK_JUMP_THRESHOLD_NS && clockJumps < MAX_CLOCK_JUMP_FORGIVENESS) {
					clockJumps++;
					accountedNs += 100_000L;
				} else {
					accountedNs += step;
				}
				if (accountedNs >= QUIESCE_DEADLINE_NS) {
					markFailed(FAIL_QUIESCE_TIMEOUT, "quiesceAndDrain timed out (target=" + targetSeq
						+ " ack=" + quiesceAck.get() + " pres=" + presentedSeq.get() + " fence=" + done + ")");
					return false;
				}
				if (accountedNs > 2_000_000L) {
					Win32DisplayRuntime.parkNanos(100_000L);
				}
			}
			if (workerParked.get() && t != null) {
				LockSupport.unpark(t);
			}
			Thread.onSpinWait();
		}
	}

	/**
	 * Render thread: resizes the child HWND, swapchain, and shared D3D11 textures after the caller
	 * has already quiesced the worker via {@link #quiesceAndDrain(long)} and released backend imports.
	 * Note: keeps {@code ringSize} constant across same-generation resizes; caller should recreate
	 * the core if {@link #chooseRingSize(int, int)} changes (e.g., 1080p <-> 4K).
	 */
	public void resizeAfterQuiesce(int newW, int newH) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			releaseSizedTextures();
			ffiSetWindowPos(stack, childHwnd, 0L, 0, 0, newW, newH, SWP_NOZORDER | SWP_NOACTIVATE);
			int hr = ffiResizeBuffers(stack, dxgiSwapChain, swapBufferCount, newW, newH,
				DXGI_FORMAT_R8G8B8A8_UNORM, DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING);
			if (hr < 0) {
				throw new IllegalStateException("ResizeBuffers hr=0x" + Integer.toHexString(hr));
			}
			createSizedTextures(stack, newW, newH);
			this.width = newW;
			this.height = newH;
			// Require a fresh present at the new size before showing if hidden.
			if (!childVisible) {
				showAfterSeq = Long.MAX_VALUE;
			}
		}
	}

	/**
	 * Stops the worker thread and releases all native COM/Win32 resources ONLY if the worker
	 * thread has confirmed exit. If a hung driver keeps the worker alive past 1.5 s, hides the
	 * child window and safely retains the generation's COM handles instead of causing UAF.
	 *
	 * @return {@code true} if the worker exited and all native handles were released; {@code false}
	 *         if the worker stayed alive and the caller must also retain its imported backend objects.
	 */
	public boolean destroy() {
		showChildNow(false);
		Thread t = workerThread;
		boolean workerExited = true;
		if (t != null) {
			workerStop.set(true);
			LockSupport.unpark(t);
			try {
				t.join(1_500L);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			workerExited = !t.isAlive();
			if (workerExited) {
				workerThread = null;
			} else {
				LOGGER.warn("Ephemera-DxgiPresent ({}) did not exit within 1.5s; leaking generation safely to avoid native UAF",
					backendTag);
				reportFailure("worker join timed out");
				return false;
			}
		}
		if (workerFailed.get()) reportFailure("worker stopped");
		releaseSizedTextures();
		comRelease(d3dDxDoneFence); d3dDxDoneFence = 0L;
		comRelease(dxgiSwapChain); dxgiSwapChain = 0L;
		comRelease(dxgiFactory5); dxgiFactory5 = 0L;
		comRelease(dxgiDevice1); dxgiDevice1 = 0L;
		comRelease(d3dContext4); d3dContext4 = 0L;
		comRelease(d3dContext); d3dContext = 0L;
		comRelease(d3dDevice5); d3dDevice5 = 0L;
		comRelease(d3dDevice); d3dDevice = 0L;
		if (childHwnd != 0L && pDestroyWindow != 0L) {
			JNI.callPI(childHwnd, pDestroyWindow);
			childHwnd = 0L;
		}
		childVisible = false;
		return true;
	}

	public long[] consumeDiagTotals() {
		return new long[]{
			diagDxFrames.getAndSet(0L),
			diagDxTotNs.getAndSet(0L),
			diagDxWaitNs.getAndSet(0L),
			diagDxCopyNs.getAndSet(0L),
			diagDxPresNs.getAndSet(0L),
			diagBusyFrames.getAndSet(0L),
			diagBusyRetries.getAndSet(0L),
			diagBusyPresentNs.getAndSet(0L),
			diagBusyGapFour.getAndSet(0L)
		};
	}

	private void markFailed(String reason) {
		markFailed(FAIL_FATAL, reason);
	}

	private void markFailed(int kind, String reason) {
		if (failureReason == null) {
			failureReason = reason;
		} else if (!failureReason.equals(reason)) {
			LOGGER.warn("DXGI {} additional failure after {}: {}", backendTag, failureReason, reason);
		}
		if (kind == FAIL_FATAL) {
			failureKind.set(FAIL_FATAL);
		} else {
			// Never downgrade an existing fatal D3D11/DXGI error.
			failureKind.compareAndSet(FAIL_NONE, kind);
		}
		workerFailed.set(true);
	}

	/**
	 * Worker-thread-only: signals and flushes {@code d3dDxDoneFence} through the latest presented
	 * sequence if an odd frame (skipped under {@code signalInterval > 1}) or a post-Present signal
	 * has not yet been flushed to WDDM.
	 */
	private boolean flushPendingD3dSignalOnWorker(String context) {
		long pres = workerPresentedSeq;
		if (pres <= 0L || d3dContext4 == 0L || d3dDxDoneFence == 0L || pCtxSignal == 0L || pCtxFlush == 0L) {
			return true;
		}
		if (workerLastSignaled < pres) {
			int hr = JNI.callPPJI(d3dContext4, d3dDxDoneFence, pres, pCtxSignal);
			if (hr < 0) {
				markFailed(context + " Signal hr=0x" + Integer.toHexString(hr));
				return false;
			}
			JNI.callPV(d3dContext4, pCtxFlush);
			workerLastSignaled = pres;
			workerSignalNeedsFlush = false;
			flushedSignaledSeq.set(pres);
		} else if (workerSignalNeedsFlush) {
			JNI.callPV(d3dContext4, pCtxFlush);
			workerSignalNeedsFlush = false;
			flushedSignaledSeq.set(workerLastSignaled);
		}
		return true;
	}

	private void workerLoop() {
		boolean glWorker = "OpenGL".equals(backendTag);
		try (var retryTimer = glWorker ? null : new Win32DisplayRuntime.PresentRetryTimer()) {
			if (WORKER_NORMAL_PRIO) {
				Win32DisplayRuntime.boostCurrentThreadNormalPrioHighQoS();
			} else {
				Win32DisplayRuntime.boostPresentLaneHighQoS();
			}
			setWorkerPhase(PHASE_IDLE, 0L);
			long cur = 0L;
			int deferredReductions = 0;
			var timing = new VulkanFlipPresent.Timing();
			long lastBusySeq = 0L;
			final boolean adaptiveRetry = !glWorker && Boolean.getBoolean("ephemera.vulkan.dxgiAdaptiveRetry");
			final VulkanSignalPolicy recovery = !glWorker && beforeCopyHook != null && ringSize >= 8
				&& signalInterval == 1 && signalBeforePresent && !FORCE_SIGNAL_SETTINGS
				? new VulkanSignalPolicy() : null;
			final java.util.function.IntUnaryOperator present = flags -> JNI.callPI(dxgiSwapChain, 0, flags, pSwapPresent);
			final Runnable flushCopy = () -> JNI.callPV(d3dContext4, pCtxFlush);
			final Runnable backoff = () -> {
				if (System.nanoTime() - workerPhaseStartNs < VulkanFlipPresent.SPIN_NS) {
					for (int i = 0; i < 32; i++) Thread.onSpinWait();
				} else if (retryTimer == null || !retryTimer.waitForRetry()) {
					LockSupport.parkNanos(this, 2_000_000L);
				}
			};
			workerPresentedSeq = 0L;
			workerLastSignaled = 0L;
			workerSignalNeedsFlush = false;
			final Runnable flushHookSignal = () -> {
				if (!flushPendingD3dSignalOnWorker("BeforeCopy stall")) workerStop.set(true);
			};
			while (true) {
				if (workerStop.get()) {
					break;
				}
				long avail = enqueuedSeq.get();
				if (cur >= avail) {
					if (workerPhase != PHASE_IDLE) {
						setWorkerPhase(PHASE_IDLE, cur);
					}
					long qTarget = quiesceTarget.get();
					if (qTarget > quiesceAck.get() && cur >= qTarget) {
						if (!flushPendingD3dSignalOnWorker("Idle quiesce")) {
							break;
						}
						quiesceAck.set(cur);
						// Remain cleanly parked until new frames arrive or shutdown.
						workerParked.set(true);
						if (enqueuedSeq.get() <= cur && quiesceTarget.get() <= cur && !workerStop.get()) {
							LockSupport.parkNanos(this, WORKER_MAX_PARK_NS);
						}
						workerParked.set(false);
						continue;
					}
					if (workerStop.get()) {
						break;
					}
					long spinStart = System.nanoTime();
					int spins = 0;
					while (cur >= enqueuedSeq.get() && quiesceTarget.get() <= quiesceAck.get() && !workerStop.get()) {
						Thread.onSpinWait();
						Thread.onSpinWait();
						Thread.onSpinWait();
						Thread.onSpinWait();
						if ((++spins & 15) == 0 && System.nanoTime() - spinStart >= WORKER_SPIN_NS) {
							workerParked.set(true);
							if (cur >= enqueuedSeq.get() && quiesceTarget.get() <= quiesceAck.get() && !workerStop.get()) {
								LockSupport.parkNanos(this, WORKER_MAX_PARK_NS);
							}
							workerParked.set(false);
							break;
						}
					}
					continue;
				}
				cur++;
				int qIdx = (int) ((cur - 1L) & ringMask);
				int slot = queueSlots[qIdx];
				long seq = queueSeqs[qIdx];
				long token = queueTokens[qIdx];
				long tex = d3dSharedTex[slot];
				long back = dxgiBackBuffer;
				if (tex == 0L || back == 0L) {
					markFailed("Null D3D11 texture/backbuffer on seq=" + seq);
					break;
				}
				long t0 = diag ? System.nanoTime() : 0L;
				if (beforeCopyHook != null) {
					setWorkerPhase(PHASE_VK_WAIT, seq);
					if (!beforeCopyHook.awaitReady(slot, seq, token, workerStop, flushHookSignal)) {
						// Ensure any prior presented odd/post-Present frame has a flushed D3D11 fence
						// before marking the worker failed so transient Vulkan recovery sees true D3D11 progress.
						if (!workerFailed.get()) flushPendingD3dSignalOnWorker("BeforeCopy exit");
						if (!workerStop.get()) {
							markFailed(FAIL_BEFORE_COPY, "beforeCopyHook failed on seq=" + seq);
						}
						break;
					}
				}
				if (workerStop.get() || workerFailed.get()) {
					break;
				}
				long tCopy0 = diag ? System.nanoTime() : 0L;
				setWorkerPhase(PHASE_COPY, seq);
				JNI.callPPPV(d3dContext4, back, tex, pCtxCopyRes);
				boolean shouldSignal = (seq & signalMask) == 0L;
				// Only combine already queued copies. Keep every copy, Present and Vulkan wait.
				// Quiesce and a stalled/failed timeline hook still flush the last odd copy.
				if (recovery != null && !lowFpsMode && (seq & 1L) != 0
						&& recovery.pair(seq, enqueuedSeq.get(), workerPhaseStartNs)) {
					shouldSignal = false;
					pairedSignals++;
				}
				if (signalBeforePresent && shouldSignal) {
					setWorkerPhase(PHASE_SIGNAL, seq);
					int hr = JNI.callPPJI(d3dContext4, d3dDxDoneFence, seq, pCtxSignal);
					if (hr < 0) {
						markFailed("Signal(before) hr=0x" + Integer.toHexString(hr));
						break;
					}
					workerLastSignaled = seq;
					if (recovery != null && !lowFpsMode) {
						long now = System.nanoTime();
						if (recovery.record(now, now - workerPhaseStartNs)) {
							LOGGER.debug("Vulkan DXGI pairing queued fence signals for 2s at seq={}", seq);
						}
					}
				}
				if (DUMP_BMP_PATH != null && !bmpDumped && seq == DUMP_BMP_FRAME) {
					bmpDumped = true;
					dumpBackbufferBmp(back, width, height, DUMP_BMP_PATH);
				}
				int wantLatency = vulkanLatencyChangeFailed ? appliedMaxLatency : desiredMaxLatency.get();
				// Lowering the limit under a backlog can block the next Present. Let already
				// submitted copies retire first. No waits and no writes to the render-thread cache.
				boolean defer = false;
				if (wantLatency > 0 && wantLatency < appliedMaxLatency && (glWorker || dynamicVulkanLatency)
						&& pFenceGetCompletedValue != 0L && d3dDxDoneFence != 0L) {
					long completed = JNI.callPP(d3dDxDoneFence, pFenceGetCompletedValue);
					if (completed == -1L) {
						markFailed("Device removed while checking presentation backlog");
						break;
					}
					defer = com.ephemera.core.pacing.DxgiOwnershipPolicy.deferGlLatencyReduction(
						appliedMaxLatency, wantLatency, seq - 1L, completed, deferredReductions);
				}
				deferredReductions = defer ? deferredReductions + 1 : 0;
				if (!defer && wantLatency > 0 && wantLatency != appliedMaxLatency && dxgiDevice1 != 0L && pSetMaxFrameLatency != 0L) {
					setWorkerPhase(PHASE_LATENCY, seq);
					int latHr = JNI.callPI(dxgiDevice1, wantLatency, pSetMaxFrameLatency);
					if (latHr >= 0) {
						appliedMaxLatency = wantLatency;
					} else {
						if (dynamicVulkanLatency) vulkanLatencyChangeFailed = true;
						desiredMaxLatency.set(appliedMaxLatency);
					}
				}
				long tPres0 = diag ? System.nanoTime() : 0L;
				if (workerStop.get() || workerFailed.get()) break;
				setWorkerPhase(PHASE_PRESENT, seq);
				long presentStart = workerPhaseStartNs;
				int hr = glWorker ? JNI.callPI(dxgiSwapChain, 0, DXGI_PRESENT_ALLOW_TEARING, pSwapPresent)
					: VulkanFlipPresent.present(DXGI_PRESENT_ALLOW_TEARING, present, flushCopy, workerStop,
						System::nanoTime, backoff, timing, presentStart, adaptiveRetry);
				long presentNs = glWorker ? 0L : System.nanoTime() - presentStart;
				if (presentNs >= 2_000_000L) slowPresent = timing.snapshot(seq, presentNs);
				workerSignalNeedsFlush = false;
				if (hr < 0) {
					if (hr == VulkanFlipPresent.STILL_DRAWING && workerStop.get()) break;
					markFailed("Present hr=0x" + Integer.toHexString(hr) + " seq=" + seq
						+ " elapsedUs=" + (System.nanoTime() - workerPhaseStartNs) / 1000L);
					break;
				}
				// Present() flushes any earlier Signal(after) AND any Signal(before) queued on this frame.
				if (workerLastSignaled > flushedSignaledSeq.get()) {
					flushedSignaledSeq.set(workerLastSignaled);
				}
				if (!signalBeforePresent && shouldSignal) {
					setWorkerPhase(PHASE_SIGNAL, seq);
					hr = JNI.callPPJI(d3dContext4, d3dDxDoneFence, seq, pCtxSignal);
					if (hr < 0) {
						markFailed("Signal(after) hr=0x" + Integer.toHexString(hr));
						break;
					}
					workerLastSignaled = seq;
					workerSignalNeedsFlush = true;
				}
				long tEnd = diag ? System.nanoTime() : 0L;
				workerPresentedSeq = seq;
				presentedSeq.set(seq);
				// A driver may block inside Present despite DO_NOT_WAIT. Publish a successful
				// frame once, then stop before the next copy if presentation has wedged.
				if (!glWorker && System.nanoTime() - presentStart >= VulkanFlipPresent.BUDGET_NS) {
					markFailed("Vulkan Present exceeded the 100 ms budget on seq=" + seq);
					break;
				}
				setWorkerPhase(PHASE_IDLE, seq);
				if (diag) {
					if (!glWorker && timing.retries() != 0) {
						diagBusyFrames.incrementAndGet();
						diagBusyRetries.addAndGet(timing.retries());
						diagBusyPresentNs.addAndGet(presentNs);
						if (lastBusySeq != 0L && seq - lastBusySeq == 4L) diagBusyGapFour.incrementAndGet();
						lastBusySeq = seq;
					}
					diagDxTotNs.addAndGet(tEnd - t0);
					diagDxWaitNs.addAndGet(tCopy0 - t0);
					diagDxCopyNs.addAndGet(tPres0 - tCopy0);
					diagDxPresNs.addAndGet(tEnd - tPres0);
					diagDxFrames.incrementAndGet();
				}
			}
		} catch (Throwable t) {
			markFailed("Uncaught exception in Ephemera-DxgiPresent: " + t);
			LOGGER.warn("Ephemera-DxgiPresent ({}) crashed: {}", backendTag, t.toString());
		} finally {
			setWorkerPhase(PHASE_IDLE, presentedSeq.get());
		}
	}

	private void dumpBackbufferBmp(long backTex, int w, int h, String path) {
		if (backTex == 0L || d3dDevice == 0L || d3dContext4 == 0L || w <= 0 || h <= 0) {
			return;
		}
		long staging = 0L;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			ByteBuffer desc = stack.calloc(44);
			desc.putInt(0, w);
			desc.putInt(4, h);
			desc.putInt(8, 1);
			desc.putInt(12, 1);
			desc.putInt(16, DXGI_FORMAT_R8G8B8A8_UNORM);
			desc.putInt(20, 1);
			desc.putInt(28, 3); // D3D11_USAGE_STAGING
			desc.putInt(36, 0x20000); // D3D11_CPU_ACCESS_READ
			PointerBuffer pp = stack.callocPointer(1);
			int hr = JNI.callPPPPI(d3dDevice, MemoryUtil.memAddress(desc), 0L, MemoryUtil.memAddress(pp), vtbl(d3dDevice, 5));
			if (hr < 0) return;
			staging = pp.get(0);
			JNI.callPPPV(d3dContext4, staging, backTex, pCtxCopyRes);
			ByteBuffer mapped = stack.calloc(24);
			long pt = LibFFI.ffi_type_pointer.address();
			long ut = LibFFI.ffi_type_uint32.address();
			hr = ffiCallInt(stack, vtbl(d3dContext4, 14),
				new long[]{pt, pt, ut, ut, ut, pt},
				new long[]{ffiPtr(stack, d3dContext4), ffiPtr(stack, staging), ffiI32(stack, 0), ffiI32(stack, 1), ffiI32(stack, 0), ffiPtr(stack, MemoryUtil.memAddress(mapped))});
			if (hr < 0) return;
			try {
				long pData = mapped.getLong(0);
				int rowPitch = mapped.getInt(8);
				int rowBytes = ((w * 3 + 3) & ~3);
				int imgSize = rowBytes * h;
				byte[] out = new byte[54 + imgSize];
				out[0] = 'B'; out[1] = 'M';
				int fileSize = out.length;
				out[2] = (byte) fileSize; out[3] = (byte) (fileSize >> 8); out[4] = (byte) (fileSize >> 16); out[5] = (byte) (fileSize >> 24);
				out[10] = 54; out[14] = 40;
				out[18] = (byte) w; out[19] = (byte) (w >> 8); out[20] = (byte) (w >> 16); out[21] = (byte) (w >> 24);
				out[22] = (byte) h; out[23] = (byte) (h >> 8); out[24] = (byte) (h >> 16); out[25] = (byte) (h >> 24);
				out[26] = 1; out[28] = 24;
				out[34] = (byte) imgSize; out[35] = (byte) (imgSize >> 8); out[36] = (byte) (imgSize >> 16); out[37] = (byte) (imgSize >> 24);
				for (int y = 0; y < h; y++) {
					long srcRow = pData + (long) (h - 1 - y) * rowPitch;
					int dstRow = 54 + y * rowBytes;
					for (int x = 0; x < w; x++) {
						int rgba = MemoryUtil.memGetInt(srcRow + (long) x * 4L);
						out[dstRow + x * 3] = (byte) ((rgba >> 16) & 0xFF);
						out[dstRow + x * 3 + 1] = (byte) ((rgba >> 8) & 0xFF);
						out[dstRow + x * 3 + 2] = (byte) (rgba & 0xFF);
					}
				}
				java.nio.file.Files.write(java.nio.file.Path.of(path), out);
				LOGGER.info("Dumped D3D11 DXGI backbuffer [{}] ({}x{}) to {}", backendTag, w, h, path);
			} finally {
				JNI.callPPV(d3dContext4, staging, 0, vtbl(d3dContext4, 15));
			}
		} catch (Throwable t) {
			LOGGER.warn("DXGI backbuffer dump failed: {}", t.toString());
		} finally {
			comRelease(staging);
		}
	}

	// --- Low-level COM + LibFFI helpers (init/resize only; zero per-frame usage) ---

	private static long vtbl(long comObj, int index) {
		return MemoryUtil.memGetAddress(MemoryUtil.memGetAddress(comObj) + (long) index * 8L);
	}

	private static void comRelease(long obj) {
		if (obj != 0L) {
			JNI.callPI(obj, vtbl(obj, 2));
		}
	}

	private static long makeGuid(MemoryStack stack, int d1, int d2, int d3, int... d4) {
		ByteBuffer b = stack.malloc(16);
		b.putInt(0, d1);
		b.putShort(4, (short) d2);
		b.putShort(6, (short) d3);
		for (int i = 0; i < 8; i++) {
			b.put(8 + i, (byte) d4[i]);
		}
		return MemoryUtil.memAddress(b);
	}

	private static long ffiPtr(MemoryStack stack, long val) { return MemoryUtil.memAddress(stack.pointers(val)); }
	private static long ffiI32(MemoryStack stack, int val) { return MemoryUtil.memAddress(stack.ints(val)); }
	private static long ffiU64(MemoryStack stack, long val) { return MemoryUtil.memAddress(stack.longs(val)); }

	private static int ffiCallInt(MemoryStack stack, long fn, long[] types, long[] values) {
		FFICIF cif = FFICIF.calloc(stack);
		PointerBuffer pTypes = stack.mallocPointer(types.length);
		PointerBuffer pVals = stack.mallocPointer(values.length);
		for (int i = 0; i < types.length; i++) {
			pTypes.put(i, types[i]);
			pVals.put(i, values[i]);
		}
		int status = LibFFI.ffi_prep_cif(cif, LibFFI.FFI_DEFAULT_ABI, LibFFI.ffi_type_sint32, pTypes);
		if (status != LibFFI.FFI_OK) throw new IllegalStateException("ffi_prep_cif failed: " + status);
		ByteBuffer ret = stack.calloc(8);
		LibFFI.ffi_call(cif, fn, ret, pVals);
		return ret.getInt(0);
	}

	private static long ffiCallPtr(MemoryStack stack, long fn, long[] types, long[] values) {
		FFICIF cif = FFICIF.calloc(stack);
		PointerBuffer pTypes = stack.mallocPointer(types.length);
		PointerBuffer pVals = stack.mallocPointer(values.length);
		for (int i = 0; i < types.length; i++) {
			pTypes.put(i, types[i]);
			pVals.put(i, values[i]);
		}
		int status = LibFFI.ffi_prep_cif(cif, LibFFI.FFI_DEFAULT_ABI, LibFFI.ffi_type_pointer, pTypes);
		if (status != LibFFI.FFI_OK) throw new IllegalStateException("ffi_prep_cif failed: " + status);
		ByteBuffer ret = stack.calloc(8);
		LibFFI.ffi_call(cif, fn, ret, pVals);
		return ret.getLong(0);
	}

	private static long ffiCreateWindowExW(MemoryStack stack, int exStyle, long cls, long title, int style,
			int x, int y, int w, int h, long parent, long menu, long hInst, long param) {
		long p = LibFFI.ffi_type_pointer.address();
		long u = LibFFI.ffi_type_uint32.address();
		long s = LibFFI.ffi_type_sint32.address();
		return ffiCallPtr(stack, pCreateWindowExW,
			new long[]{u, p, p, u, s, s, s, s, p, p, p, p},
			new long[]{ffiI32(stack, exStyle), ffiPtr(stack, cls), ffiPtr(stack, title), ffiI32(stack, style),
				ffiI32(stack, x), ffiI32(stack, y), ffiI32(stack, w), ffiI32(stack, h),
				ffiPtr(stack, parent), ffiPtr(stack, menu), ffiPtr(stack, hInst), ffiPtr(stack, param)});
	}

	private static void ffiSetWindowPos(MemoryStack stack, long hwnd, long insertAfter, int x, int y, int cx, int cy, int flags) {
		long p = LibFFI.ffi_type_pointer.address();
		long s = LibFFI.ffi_type_sint32.address();
		long u = LibFFI.ffi_type_uint32.address();
		ffiCallInt(stack, pSetWindowPos,
			new long[]{p, p, s, s, s, s, u},
			new long[]{ffiPtr(stack, hwnd), ffiPtr(stack, insertAfter), ffiI32(stack, x), ffiI32(stack, y),
				ffiI32(stack, cx), ffiI32(stack, cy), ffiI32(stack, flags)});
	}

	private static int ffiD3D11CreateDevice(MemoryStack stack, long adapter, int driverType, long software, int flags,
			long featureLevels, int numLevels, int sdkVer, long ppDev, long pFeatureLevel, long ppCtx) {
		long p = LibFFI.ffi_type_pointer.address();
		long u = LibFFI.ffi_type_uint32.address();
		return ffiCallInt(stack, pD3D11CreateDevice,
			new long[]{p, u, p, u, p, u, u, p, p, p},
			new long[]{ffiPtr(stack, adapter), ffiI32(stack, driverType), ffiPtr(stack, software), ffiI32(stack, flags),
				ffiPtr(stack, featureLevels), ffiI32(stack, numLevels), ffiI32(stack, sdkVer),
				ffiPtr(stack, ppDev), ffiPtr(stack, pFeatureLevel), ffiPtr(stack, ppCtx)});
	}

	private static int ffiCreateSwapChainForHwnd(MemoryStack stack, long factory, long dev, long hwnd,
			long pDesc, long pFsDesc, long pRestrict, long ppSc) {
		long p = LibFFI.ffi_type_pointer.address();
		return ffiCallInt(stack, vtbl(factory, 15),
			new long[]{p, p, p, p, p, p, p},
			new long[]{ffiPtr(stack, factory), ffiPtr(stack, dev), ffiPtr(stack, hwnd),
				ffiPtr(stack, pDesc), ffiPtr(stack, pFsDesc), ffiPtr(stack, pRestrict), ffiPtr(stack, ppSc)});
	}

	private static int ffiResizeBuffers(MemoryStack stack, long swapChain, int bufCount, int w, int h, int format, int flags) {
		long p = LibFFI.ffi_type_pointer.address();
		long u = LibFFI.ffi_type_uint32.address();
		return ffiCallInt(stack, vtbl(swapChain, 13),
			new long[]{p, u, u, u, u, u},
			new long[]{ffiPtr(stack, swapChain), ffiI32(stack, bufCount), ffiI32(stack, w), ffiI32(stack, h),
				ffiI32(stack, format), ffiI32(stack, flags)});
	}

	private static int ffiCreateSharedHandle(MemoryStack stack, long comObj, long fnAddr, long pAttr, int access, long pName, long pHandle) {
		long p = LibFFI.ffi_type_pointer.address();
		long u = LibFFI.ffi_type_uint32.address();
		return ffiCallInt(stack, fnAddr,
			new long[]{p, p, u, p, p},
			new long[]{ffiPtr(stack, comObj), ffiPtr(stack, pAttr), ffiI32(stack, access), ffiPtr(stack, pName), ffiPtr(stack, pHandle)});
	}

	private static int ffiCreateFence(MemoryStack stack, long dev5, long initialValue, int flags, long riid, long ppFence) {
		long p = LibFFI.ffi_type_pointer.address();
		long u64 = LibFFI.ffi_type_uint64.address();
		long u = LibFFI.ffi_type_uint32.address();
		return ffiCallInt(stack, vtbl(dev5, 68),
			new long[]{p, u64, u, p, p},
			new long[]{ffiPtr(stack, dev5), ffiU64(stack, initialValue), ffiI32(stack, flags), ffiPtr(stack, riid), ffiPtr(stack, ppFence)});
	}
}
