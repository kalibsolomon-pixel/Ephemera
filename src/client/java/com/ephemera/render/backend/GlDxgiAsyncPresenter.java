package com.ephemera.render.backend;

import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.CaptureOptimizationService;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import org.lwjgl.PointerBuffer;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.opengl.ARBDirectStateAccess;
import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.EXTMemoryObjectWin32;
import org.lwjgl.opengl.EXTSemaphore;
import org.lwjgl.opengl.EXTSemaphoreWin32;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.opengl.NVTimelineSemaphore;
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
 * Windows asynchronous OpenGL-to-DXGI Flip-Model presenter.
 *
 * <p>Eliminates synchronous WGL {@code SwapBuffers} stalls on uncapped OpenGL frames by blitting
 * each completed frame on the GPU into a bounded 4-slot ring of shared {@code ID3D11Texture2D}
 * surfaces imported via {@code GL_EXT_memory_object_win32} ({@code GL_HANDLE_TYPE_D3D11_IMAGE_EXT})
 * and synchronized strictly 1:1 on the GPU with two shared {@code ID3D11Fence} timelines
 * ({@code GL_EXT_semaphore_win32} {@code GL_HANDLE_TYPE_D3D12_FENCE_EXT}). A dedicated
 * {@code Ephemera-DxgiPresent} thread copies each shared texture to a {@code DXGI_SWAP_EFFECT_FLIP_DISCARD}
 * ({@code DXGI_PRESENT_ALLOW_TEARING}) swapchain owned by a {@code WS_DISABLED} borderless child
 * HWND, keeping all mouse/keyboard/focus routing on GLFW's parent window and allowing instant live
 * fallback to stock {@code glfwSwapBuffers} for VSync, capture, resize, or unsupported drivers.
 *
 * <p>Uses only LWJGL {@code JNI} and {@code LibFFI} (no Java 22+ FFM APIs and no Minecraft
 * version-specific imports) so the same implementation works identically on Java 21 and Java 25
 * across all supported Minecraft versions.
 */
public final class GlDxgiAsyncPresenter {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/GlDxgi");
	private static final boolean ENABLED = Platform.get() == Platform.WINDOWS
		&& !"false".equals(System.getProperty("ephemera.gl.dxgiPresent"));
	private static final int SYNC_FENCE_FLUSH = 0;
	private static final int SYNC_FENCE_BATCH = 1;
	private static final int SYNC_SEM = 2;
	private static final int SYNC_MODE = parseSyncMode(System.getProperty("ephemera.gl.dxgiSyncMode"));
	private static final boolean EXTRA_GL_FLUSH = !"false".equals(System.getProperty("ephemera.gl.dxgiExtraFlush"));
	private static final boolean TEX_BARRIER = !"false".equals(System.getProperty("ephemera.gl.dxgiTexBarrier"));
	private static final boolean CPU_DX_WAIT = "cpu".equalsIgnoreCase(System.getProperty("ephemera.gl.dxgiWaitMode"));
	private static final boolean DIAG = Boolean.getBoolean("ephemera.diag.gl");
	private static final String DUMP_BMP_PATH = System.getProperty("ephemera.gl.dxgiDumpBmp");
	private static boolean bmpDumped;

	private static final int RING = 8; // power-of-2 ring of shared textures
	private static final int MAX_QUEUED = Math.max(2, Math.min(RING - 1, Integer.getInteger("ephemera.gl.dxgiMaxQueued", 6)));
	private static final int BATCH_FLUSH_DEPTH = Math.max(1, Math.min(RING - 1, Integer.getInteger("ephemera.gl.dxgiBatchDepth", 2)));
	private static final int SWAPCHAIN_BUFFERS = 4;
	private static final long WORKER_SPIN_NS = 250_000L;

	private static int parseSyncMode(String raw) {
		if ("sem".equalsIgnoreCase(raw)) return SYNC_SEM;
		if ("fence-flush".equalsIgnoreCase(raw)) return SYNC_FENCE_FLUSH;
		return SYNC_FENCE_BATCH;
	}

	private static final int WS_CHILD = 0x40000000;
	private static final int WS_VISIBLE = 0x10000000;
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
	private static final int D3D11_FENCE_FLAG_SHARED = 0x2;
	private static final int DXGI_SHARED_RESOURCE_RW = 0x80000001;
	private static final int GENERIC_ALL = 0x10000000;

	// Lazy native libraries (loaded only on Windows when GL DXGI interop is eligible).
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

	// State owned by the OpenGL render thread (except lock-free presenter queue fields).
	private static boolean permanentFallback;
	private static boolean initialized;
	private static boolean childVisible;
	private static long ownerGlfwWindow;
	private static long parentHwnd;
	private static long childHwnd;
	private static int curWidth;
	private static int curHeight;

	// D3D11 / DXGI COM pointers
	private static long d3dDevice;
	private static long d3dDevice5;
	private static long d3dContext;
	private static long d3dContext4;
	private static long dxgiFactory5;
	private static long dxgiSwapChain;
	private static long dxgiBackBuffer;
	private static final long[] d3dSharedTex = new long[RING];
	private static final long[] d3dSharedHandles = new long[RING];
	private static long d3dGlDoneFence;
	private static long d3dDxDoneFence;
	private static long d3dGlDoneHandle;
	private static long d3dDxDoneHandle;
	private static long pCtxWait;
	private static long pCtxSignal;
	private static long pCtxCopyRes;
	private static long pCtxFlush;
	private static long pSwapPresent;
	private static long pFenceGetCompletedValue;

	// OpenGL objects & persistent native scratch buffers (zero per-frame heap/stack allocs)
	private static final int[] glMemObjs = new int[RING];
	private static final int[] glSharedTex = new int[RING];
	private static final int[] glSharedFbo = new int[RING];
	private static int glDoneSem;
	private static int dxDoneSem;
	private static int glSrcFbo;
	private static int lastSrcTexId;
	private static long scratchAddr; // 16 bytes: [0]=emptyInt, [4]=texId, [8]=layoutGeneral

	// Lock-free SPSC ring between OpenGL render thread and Ephemera-DxgiPresent
	private static final long[] slotLastSeq = new long[RING];
	private static final long[] slotGlSync = new long[RING];
	private static final int[] queueSlots = new int[RING];
	private static final long[] queueSeqs = new long[RING];
	private static long renderSeq;
	private static long nextToDxgi = 1L;
	private static final AtomicLong enqueuedSeq = new AtomicLong(0);
	private static final AtomicLong presentedSeq = new AtomicLong(0);
	private static final AtomicBoolean workerParked = new AtomicBoolean(false);
	private static final AtomicBoolean workerStop = new AtomicBoolean(false);
	private static final AtomicBoolean workerFailed = new AtomicBoolean(false);
	private static volatile Thread workerThread;

	// Optional diagnostics
	private static long diagLastReportNs;
	private static long diagFrames;
	private static long diagGlWaitNs;
	private static long diagGlWaitSemNs;
	private static long diagGlBlitNs;
	private static long diagGlSigSemNs;
	private static long diagGlFlushNs;
	private static final AtomicLong diagDxTotNs = new AtomicLong(0);
	private static final AtomicLong diagDxCopyNs = new AtomicLong(0);
	private static final AtomicLong diagDxPresNs = new AtomicLong(0);
	private static final AtomicLong diagDxFrames = new AtomicLong(0);

	private GlDxgiAsyncPresenter() {}

	public static boolean isEnabled() {
		return ENABLED && !permanentFallback;
	}

	public static boolean isActive() {
		return initialized && childVisible && !permanentFallback && !workerFailed.get();
	}

	/** Polls completed OpenGL frame fences early (e.g. at frame start) so DXGI never starves. */
	public static void pollReadyFrames() {
		if (!initialized || SYNC_MODE == SYNC_SEM || workerFailed.get()) {
			return;
		}
		pollReadyFramesInternal(false);
	}

	private static void pollReadyFramesInternal(boolean batchFlush) {
		boolean pushed = false;
		while (nextToDxgi <= renderSeq) {
			int ks = (int) ((nextToDxgi - 1L) & (RING - 1));
			long sync = slotGlSync[ks];
			if (sync == 0L) {
				break;
			}
			int flags = (batchFlush && (renderSeq - nextToDxgi >= BATCH_FLUSH_DEPTH)) ? GL32C.GL_SYNC_FLUSH_COMMANDS_BIT : 0;
			int res = GL32C.glClientWaitSync(sync, flags, 0L);
			if (res == GL32C.GL_ALREADY_SIGNALED || res == GL32C.GL_CONDITION_SATISFIED) {
				GL32C.glDeleteSync(sync);
				slotGlSync[ks] = 0L;
				queueSlots[ks] = ks;
				queueSeqs[ks] = nextToDxgi;
				enqueuedSeq.lazySet(nextToDxgi);
				nextToDxgi++;
				pushed = true;
			} else {
				break;
			}
		}
		if (pushed && workerParked.get()) {
			Thread t = workerThread;
			if (t != null) {
				LockSupport.unpark(t);
			}
		}
	}

	private static void drainPendingGlSyncs() {
		if (SYNC_MODE == SYNC_SEM) {
			return;
		}
		while (nextToDxgi <= renderSeq) {
			int ks = (int) ((nextToDxgi - 1L) & (RING - 1));
			long sync = slotGlSync[ks];
			if (sync != 0L) {
				GL32C.glClientWaitSync(sync, GL32C.GL_SYNC_FLUSH_COMMANDS_BIT, 200_000_000L);
				GL32C.glDeleteSync(sync);
				slotGlSync[ks] = 0L;
			}
			queueSlots[ks] = ks;
			queueSeqs[ks] = nextToDxgi;
			enqueuedSeq.lazySet(nextToDxgi);
			nextToDxgi++;
		}
		if (workerParked.get()) {
			Thread t = workerThread;
			if (t != null) {
				LockSupport.unpark(t);
			}
		}
	}

	/**
	 * Attempts to present the completed OpenGL color texture asynchronously through DXGI Flip-Model.
	 *
	 * <p>Returns {@code true} if the frame was blitted into a shared texture, GPU-signaled, and
	 * queued 1:1 to {@code Ephemera-DxgiPresent} (caller should skip vanilla FBO-0 blit and
	 * {@code glfwSwapBuffers}). Returns {@code false} when stock WGL presentation should run
	 * instead (VSync on, capture active, zero/mismatched size, unsupported GPU, or fallback).
	 */
	public static boolean tryBlitAndQueue(long glfwWindow, int glColorTexId, int texW, int texH,
			int swapW, int swapH, boolean uncapped) {
		if (!ENABLED || permanentFallback) {
			return false;
		}
		if (!uncapped || glfwWindow == 0L || glColorTexId <= 0
			|| swapW <= 0 || swapH <= 0 || texW != swapW || texH != swapH
			|| CaptureOptimizationService.isCaptureActive()) {
			hideAndDrain();
			return false;
		}
		if (workerFailed.get()) {
			LOGGER.warn("Ephemera-DxgiPresent reported an error; falling back to stock WGL SwapBuffers");
			destroyInternal(true);
			return false;
		}
		if (!initialized || ownerGlfwWindow != glfwWindow) {
			if (!initForWindow(glfwWindow, swapW, swapH)) {
				return false;
			}
		} else if (curWidth != swapW || curHeight != swapH) {
			if (!resize(swapW, swapH)) {
				return false;
			}
		}
		if (!childVisible) {
			showChild(true);
		}

		long seq = ++renderSeq;
		int slot = (int) ((seq - 1L) & (RING - 1));
		long prevSeq = slotLastSeq[slot];

		// Bounded backpressure (at most MAX_QUEUED frames in flight; in fence mode also ensure
		// this slot's previous GL render finished, was presented by DXGI, and D3D11 CopyResource retired).
		long waitStart = System.nanoTime();
		if (SYNC_MODE != SYNC_SEM) {
			pollReadyFramesInternal(false);
			long neededFence = prevSeq > 0L ? ((prevSeq + 3L) & ~3L) : 0L;
			if (neededFence > 0L && nextToDxgi <= neededFence) {
				while (nextToDxgi <= neededFence) {
					int ks = (int) ((nextToDxgi - 1L) & (RING - 1));
					long sync = slotGlSync[ks];
					if (sync != 0L) {
						GL32C.glClientWaitSync(sync, GL32C.GL_SYNC_FLUSH_COMMANDS_BIT, 200_000_000L);
						GL32C.glDeleteSync(sync);
						slotGlSync[ks] = 0L;
					}
					queueSlots[ks] = ks;
					queueSeqs[ks] = nextToDxgi;
					enqueuedSeq.lazySet(nextToDxgi);
					nextToDxgi++;
				}
				if (workerParked.get()) {
					Thread t = workerThread;
					if (t != null) {
						LockSupport.unpark(t);
					}
				}
			}
			int spins = 0;
			boolean flushedOnce = false;
			while (seq - presentedSeq.get() > MAX_QUEUED
				|| (neededFence > 0L && (presentedSeq.get() < neededFence
					|| (pFenceGetCompletedValue != 0L && JNI.callPP(d3dDxDoneFence, pFenceGetCompletedValue) < neededFence)))) {
				if (workerFailed.get()) {
					renderSeq = seq - 1L;
					destroyInternal(true);
					return false;
				}
				if ((spins & 255) == 0 && nextToDxgi < seq) {
					boolean doFlush = !flushedOnce && SYNC_MODE == SYNC_FENCE_BATCH;
					flushedOnce = true;
					pollReadyFramesInternal(doFlush);
				}
				Thread.onSpinWait();
				if ((++spins & 4095) == 0 && System.nanoTime() - waitStart > 2_000_000L) {
					LockSupport.parkNanos(50_000L);
				}
			}
		} else {
			int spins = 0;
			while (seq - presentedSeq.get() >= RING) {
				if (workerFailed.get()) {
					renderSeq = seq - 1L;
					destroyInternal(true);
					return false;
				}
				Thread.onSpinWait();
				if ((++spins & 4095) == 0 && System.nanoTime() - waitStart > 2_000_000L) {
					LockSupport.parkNanos(50_000L);
				}
			}
		}
		if (DIAG) {
			diagGlWaitNs += System.nanoTime() - waitStart;
		}

		long tWait0 = DIAG ? System.nanoTime() : 0L;
		if (SYNC_MODE == SYNC_SEM && prevSeq > 0L) {
			long emptyAddr = scratchAddr;
			long texAddr = scratchAddr + 4L;
			long layAddr = scratchAddr + 8L;
			int texCount = TEX_BARRIER ? 1 : 0;
			if (CPU_DX_WAIT && pFenceGetCompletedValue != 0L) {
				int wSpins = 0;
				while (JNI.callPP(d3dDxDoneFence, pFenceGetCompletedValue) < prevSeq) {
					if (workerFailed.get()) {
						break;
					}
					Thread.onSpinWait();
					if ((++wSpins & 1023) == 0) {
						LockSupport.parkNanos(20_000L);
					}
				}
			} else {
				EXTSemaphore.glSemaphoreParameterui64EXT(dxDoneSem, EXTSemaphoreWin32.GL_D3D12_FENCE_VALUE_EXT, prevSeq);
				MemoryUtil.memPutInt(texAddr, glSharedTex[slot]);
				EXTSemaphore.nglWaitSemaphoreEXT(dxDoneSem, 0, emptyAddr, texCount, texCount != 0 ? texAddr : emptyAddr, texCount != 0 ? layAddr : emptyAddr);
			}
		}
		long tBlit0 = DIAG ? System.nanoTime() : 0L;

		if (lastSrcTexId != glColorTexId) {
			ARBDirectStateAccess.glNamedFramebufferTexture(glSrcFbo, GL30.GL_COLOR_ATTACHMENT0, glColorTexId, 0);
			lastSrcTexId = glColorTexId;
		}
		// Y-flipped GPU blit: OpenGL bottom-left origin -> D3D11 top-left origin.
		ARBDirectStateAccess.glBlitNamedFramebuffer(glSrcFbo, glSharedFbo[slot],
			0, 0, swapW, swapH,
			0, swapH, swapW, 0,
			GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
		long tSig0 = DIAG ? System.nanoTime() : 0L;
		long tFlush0;
		long tFlush1;

		if (SYNC_MODE != SYNC_SEM) {
			slotGlSync[slot] = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
			slotLastSeq[slot] = seq;
			tFlush0 = DIAG ? System.nanoTime() : 0L;
			if (SYNC_MODE == SYNC_FENCE_FLUSH) {
				GL11.glFlush();
			}
			pollReadyFramesInternal(SYNC_MODE == SYNC_FENCE_BATCH);
			tFlush1 = DIAG ? System.nanoTime() : 0L;
		} else {
			long emptyAddr = scratchAddr;
			long texAddr = scratchAddr + 4L;
			long layAddr = scratchAddr + 8L;
			int texCount = TEX_BARRIER ? 1 : 0;
			EXTSemaphore.glSemaphoreParameterui64EXT(glDoneSem, EXTSemaphoreWin32.GL_D3D12_FENCE_VALUE_EXT, seq);
			MemoryUtil.memPutInt(texAddr, glSharedTex[slot]);
			EXTSemaphore.nglSignalSemaphoreEXT(glDoneSem, 0, emptyAddr, texCount, texCount != 0 ? texAddr : emptyAddr, texCount != 0 ? layAddr : emptyAddr);
			tFlush0 = DIAG ? System.nanoTime() : 0L;
			if (EXTRA_GL_FLUSH) {
				GL11.glFlush();
			}
			tFlush1 = DIAG ? System.nanoTime() : 0L;
			slotLastSeq[slot] = seq;
			queueSlots[slot] = slot;
			queueSeqs[slot] = seq;
			enqueuedSeq.lazySet(seq);
			if (workerParked.get()) {
				Thread t = workerThread;
				if (t != null) {
					LockSupport.unpark(t);
				}
			}
		}
		if (DIAG) {
			diagGlWaitSemNs += tBlit0 - tWait0;
			diagGlBlitNs += tSig0 - tBlit0;
			diagGlSigSemNs += tFlush0 - tSig0;
			diagGlFlushNs += tFlush1 - tFlush0;
		}

		if (DIAG) {
			diagFrames++;
			long now = System.nanoTime();
			if (diagLastReportNs == 0L) {
				diagLastReportNs = now;
			} else if (now - diagLastReportNs >= 2_000_000_000L) {
				long elapsed = now - diagLastReportNs;
				long f = diagFrames;
				long df = diagDxFrames.getAndSet(0);
				long dt = diagDxTotNs.getAndSet(0);
				long dc = diagDxCopyNs.getAndSet(0);
				long dp = diagDxPresNs.getAndSet(0);
				double fps = f * 1e9 / elapsed;
				LOGGER.info("GlDxgiDiag: fps={} glWait={}us [wSem={}us blit={}us sSem={}us flush={}us] dxTot={}us [copy={}us pres={}us] (rendered={} presented={} retired={})",
					String.format("%.1f", fps),
					f > 0 ? diagGlWaitNs / f / 1000L : 0L,
					f > 0 ? diagGlWaitSemNs / f / 1000L : 0L,
					f > 0 ? diagGlBlitNs / f / 1000L : 0L,
					f > 0 ? diagGlSigSemNs / f / 1000L : 0L,
					f > 0 ? diagGlFlushNs / f / 1000L : 0L,
					df > 0 ? dt / df / 1000L : 0L,
					df > 0 ? dc / df / 1000L : 0L,
					df > 0 ? dp / df / 1000L : 0L,
					seq, presentedSeq.get(),
					pFenceGetCompletedValue != 0L ? JNI.callPP(d3dDxDoneFence, pFenceGetCompletedValue) : 0L);
				diagLastReportNs = now;
				diagFrames = 0L;
				diagGlWaitNs = 0L;
				diagGlWaitSemNs = 0L;
				diagGlBlitNs = 0L;
				diagGlSigSemNs = 0L;
				diagGlFlushNs = 0L;
			}
		}
		return true;
	}

	/** Drains queued frames and hides the child HWND so stock WGL {@code glfwSwapBuffers} is visible. */
	public static void hideAndDrain() {
		if (!initialized) {
			return;
		}
		drainPendingGlSyncs();
		drainWorker();
		if (childVisible) {
			showChild(false);
		}
	}

	/** Full shutdown cleanup (safe to call from {@code GlSurface.close()} or window destroy). */
	public static void destroy() {
		destroyInternal(false);
	}

	private static void showChild(boolean show) {
		if (childHwnd != 0L && pShowWindow != 0L) {
			JNI.callPI(childHwnd, show ? SW_SHOWNA : SW_HIDE, pShowWindow);
			childVisible = show;
		}
	}

	private static void drainWorker() {
		long target = enqueuedSeq.get();
		if (presentedSeq.get() >= target) {
			return;
		}
		if (workerParked.get()) {
			Thread t = workerThread;
			if (t != null) {
				LockSupport.unpark(t);
			}
		}
		long deadline = System.nanoTime() + 500_000_000L;
		while ((presentedSeq.get() < target
			|| (pFenceGetCompletedValue != 0L && JNI.callPP(d3dDxDoneFence, pFenceGetCompletedValue) < target))
			&& !workerFailed.get() && System.nanoTime() < deadline) {
			Thread.onSpinWait();
		}
	}

	private static boolean ensureLibraries() {
		if (libsChecked) {
			return libsAvailable;
		}
		libsChecked = true;
		if (Platform.get() != Platform.WINDOWS) {
			return false;
		}
		try {
			user32Lib = Library.loadNative(GlDxgiAsyncPresenter.class, "user32", "user32");
			kernel32Lib = Library.loadNative(GlDxgiAsyncPresenter.class, "kernel32", "kernel32");
			d3d11Lib = Library.loadNative(GlDxgiAsyncPresenter.class, "d3d11", "d3d11");
			dxgiLib = Library.loadNative(GlDxgiAsyncPresenter.class, "dxgi", "dxgi");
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

	private static boolean initForWindow(long glfwWindow, int width, int height) {
		destroyInternal(false);
		if (!ensureLibraries()) {
			permanentFallback = true;
			return false;
		}
		try {
			GLCapabilities caps = GL.getCapabilities();
			boolean hasDsa = caps != null && (caps.OpenGL45 || caps.GL_ARB_direct_state_access);
			boolean needSem = SYNC_MODE == SYNC_SEM;
			if (caps == null || !hasDsa
				|| !caps.GL_EXT_memory_object || !caps.GL_EXT_memory_object_win32
				|| (needSem && (!caps.GL_EXT_semaphore || !caps.GL_EXT_semaphore_win32 || !caps.GL_NV_timeline_semaphore))) {
				LOGGER.info("OpenGL DXGI async presenter unavailable (dsa={}, memObj={}, memWin32={}, sem={}, semWin32={}, nvTimeline={})",
					hasDsa, caps != null && caps.GL_EXT_memory_object, caps != null && caps.GL_EXT_memory_object_win32,
					caps != null && caps.GL_EXT_semaphore, caps != null && caps.GL_EXT_semaphore_win32,
					caps != null && caps.GL_NV_timeline_semaphore);
				permanentFallback = true;
				return false;
			}
			long hwnd = GLFWNativeWin32.glfwGetWin32Window(glfwWindow);
			if (hwnd == 0L) {
				permanentFallback = true;
				return false;
			}

			try (MemoryStack stack = MemoryStack.stackPush()) {
				// 1. Query OpenGL adapter LUID to guarantee same-GPU D3D11 device pairing.
				ByteBuffer glLuidBuf = stack.calloc(8);
				EXTMemoryObject.glGetUnsignedBytevEXT(EXTMemoryObjectWin32.GL_DEVICE_LUID_EXT, glLuidBuf);
				if (GL11.glGetError() != GL11.GL_NO_ERROR) {
					LOGGER.info("GL_DEVICE_LUID_EXT query failed; using stock WGL presentation");
					permanentFallback = true;
					return false;
				}
				long glLuid = glLuidBuf.getLong(0);

				long iidFactory1 = makeGuid(stack, 0x770aae78, 0xf26f, 0x4dba, 0xa8, 0x29, 0x25, 0x3c, 0x83, 0xd1, 0xb3, 0x87);
				long iidFactory5 = makeGuid(stack, 0x7632e1f5, 0xee65, 0x4dca, 0x87, 0xfd, 0x84, 0xcd, 0x75, 0xf8, 0x83, 0x8d);
				long iidDev5 = makeGuid(stack, 0x8ffde202, 0xa0e7, 0x45df, 0x9e, 0x01, 0xe8, 0x37, 0x80, 0x1b, 0x5e, 0xa0);
				long iidCtx4 = makeGuid(stack, 0x917600da, 0xf58c, 0x4c33, 0x98, 0xd8, 0x3e, 0x15, 0xb3, 0x90, 0xfa, 0x24);
				long iidFence = makeGuid(stack, 0xaffde9d1, 0x1df7, 0x4bb7, 0x8a, 0x34, 0x0f, 0x46, 0x25, 0x1d, 0xab, 0x80);

				PointerBuffer pp = stack.callocPointer(1);
				int hr = JNI.callPPI(iidFactory1, MemoryUtil.memAddress(pp), pCreateDXGIFactory1);
				if (hr < 0) {
					throw new IllegalStateException("CreateDXGIFactory1 hr=0x" + Integer.toHexString(hr));
				}
				long factory1 = pp.get(0);
				long matchedAdapter = 0L;
				try {
					hr = JNI.callPPPI(factory1, iidFactory5, MemoryUtil.memAddress(pp), vtbl(factory1, 0));
					if (hr < 0) {
						throw new IllegalStateException("QI IDXGIFactory5 hr=0x" + Integer.toHexString(hr));
					}
					dxgiFactory5 = pp.get(0);

					IntBuffer allowTear = stack.ints(0);
					hr = JNI.callPPI(dxgiFactory5, 0, MemoryUtil.memAddress(allowTear), 4, vtbl(dxgiFactory5, 28));
					if (hr < 0 || allowTear.get(0) == 0) {
						LOGGER.info("DXGI_FEATURE_PRESENT_ALLOW_TEARING unsupported; using stock WGL presentation");
						destroyInternal(true);
						return false;
					}

					// Find exact DXGI adapter matching GL_DEVICE_LUID_EXT.
					ByteBuffer adapterDesc = stack.calloc(304);
					for (int idx = 0; idx < 16; idx++) {
						hr = JNI.callPPI(factory1, idx, MemoryUtil.memAddress(pp), vtbl(factory1, 12)); // EnumAdapters1
						if (hr < 0) {
							break;
						}
						long cand = pp.get(0);
						int dhr = JNI.callPPI(cand, MemoryUtil.memAddress(adapterDesc), vtbl(cand, 8)); // GetDesc
						if (dhr >= 0 && adapterDesc.getLong(296) == glLuid) {
							matchedAdapter = cand;
							break;
						}
						comRelease(cand);
					}
					if (matchedAdapter == 0L) {
						LOGGER.info("No DXGI adapter matched GL_DEVICE_LUID_EXT=0x{}; using stock WGL presentation",
							Long.toHexString(glLuid));
						destroyInternal(true);
						return false;
					}
				} finally {
					comRelease(factory1);
				}

				// 2. Create D3D11 device on the exact matched adapter (D3D_DRIVER_TYPE_UNKNOWN = 0).
				try {
					PointerBuffer ppDev = stack.callocPointer(1);
					PointerBuffer ppCtx = stack.callocPointer(1);
					IntBuffer pFl = stack.ints(0);
					// Keep flags = 0 (not SINGLETHREADED) so AMD/NVIDIA D3D11 driver-threaded Present() stays enabled.
					hr = ffiD3D11CreateDevice(stack, matchedAdapter, 0, 0L, 0, 0L, 0, D3D11_SDK_VERSION,
						MemoryUtil.memAddress(ppDev), MemoryUtil.memAddress(pFl), MemoryUtil.memAddress(ppCtx));
					if (hr < 0) {
						throw new IllegalStateException("D3D11CreateDevice hr=0x" + Integer.toHexString(hr));
					}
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

				// 3. Create WS_DISABLED borderless child HWND covering parent's client area.
				long hInst = JNI.callPP(0L, pGetModuleHandleW);
				ByteBuffer cls = stack.UTF16("STATIC", true);
				ByteBuffer title = stack.UTF16("", true);
				childHwnd = ffiCreateWindowExW(stack, 0, MemoryUtil.memAddress(cls), MemoryUtil.memAddress(title),
					WS_CHILD | WS_VISIBLE | WS_DISABLED | WS_CLIPSIBLINGS,
					0, 0, width, height, hwnd, 0L, hInst, 0L);
				if (childHwnd == 0L) {
					throw new IllegalStateException("CreateWindowExW child failed");
				}
				childVisible = true;

				// 4. Create DXGI Flip-Discard Allow-Tearing swapchain on childHwnd.
				ByteBuffer scDesc = stack.calloc(48);
				scDesc.putInt(0, width);
				scDesc.putInt(4, height);
				scDesc.putInt(8, DXGI_FORMAT_R8G8B8A8_UNORM);
				scDesc.putInt(16, 1); // SampleDesc.Count
				scDesc.putInt(24, DXGI_USAGE_RENDER_TARGET_OUTPUT);
				scDesc.putInt(28, SWAPCHAIN_BUFFERS);
				scDesc.putInt(32, 0); // DXGI_SCALING_STRETCH
				scDesc.putInt(36, DXGI_SWAP_EFFECT_FLIP_DISCARD);
				scDesc.putInt(40, DXGI_ALPHA_MODE_IGNORE);
				scDesc.putInt(44, DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING);

				hr = ffiCreateSwapChainForHwnd(stack, dxgiFactory5, d3dDevice, childHwnd,
					MemoryUtil.memAddress(scDesc), 0L, 0L, MemoryUtil.memAddress(pp));
				if (hr < 0) throw new IllegalStateException("CreateSwapChainForHwnd hr=0x" + Integer.toHexString(hr));
				dxgiSwapChain = pp.get(0);
				JNI.callPPI(dxgiFactory5, childHwnd, DXGI_MWA_NO_ALT_ENTER, vtbl(dxgiFactory5, 8));

				// 5. Create D3D11 hardware monitored fence (signaled every 4th frame in fence-batch mode).
				hr = ffiCreateFence(stack, d3dDevice5, 0L, SYNC_MODE == SYNC_SEM ? D3D11_FENCE_FLAG_SHARED : 0, iidFence, MemoryUtil.memAddress(pp));
				if (hr < 0) throw new IllegalStateException("CreateFence dxDone hr=0x" + Integer.toHexString(hr));
				d3dDxDoneFence = pp.get(0);

				if (SYNC_MODE == SYNC_SEM) {
					hr = ffiCreateFence(stack, d3dDevice5, 0L, D3D11_FENCE_FLAG_SHARED, iidFence, MemoryUtil.memAddress(pp));
					if (hr < 0) throw new IllegalStateException("CreateFence glDone hr=0x" + Integer.toHexString(hr));
					d3dGlDoneFence = pp.get(0);

					PointerBuffer pFh = stack.callocPointer(1);
					hr = ffiCreateSharedHandle(stack, d3dGlDoneFence, vtbl(d3dGlDoneFence, 7), 0L, GENERIC_ALL, 0L, MemoryUtil.memAddress(pFh));
					if (hr < 0) throw new IllegalStateException("Fence CreateSharedHandle glDone hr=0x" + Integer.toHexString(hr));
					d3dGlDoneHandle = pFh.get(0);

					hr = ffiCreateSharedHandle(stack, d3dDxDoneFence, vtbl(d3dDxDoneFence, 7), 0L, GENERIC_ALL, 0L, MemoryUtil.memAddress(pFh));
					if (hr < 0) throw new IllegalStateException("Fence CreateSharedHandle dxDone hr=0x" + Integer.toHexString(hr));
					d3dDxDoneHandle = pFh.get(0);

					IntBuffer typeBuf = stack.ints(NVTimelineSemaphore.GL_SEMAPHORE_TYPE_TIMELINE_NV);
					glDoneSem = NVTimelineSemaphore.glCreateSemaphoresNV();
					NVTimelineSemaphore.glSemaphoreParameterivNV(glDoneSem, NVTimelineSemaphore.GL_SEMAPHORE_TYPE_NV, typeBuf);
					EXTSemaphoreWin32.glImportSemaphoreWin32HandleEXT(glDoneSem, EXTSemaphoreWin32.GL_HANDLE_TYPE_D3D12_FENCE_EXT, d3dGlDoneHandle);
					checkGl("glImportSemaphoreWin32HandleEXT glDone");

					dxDoneSem = NVTimelineSemaphore.glCreateSemaphoresNV();
					NVTimelineSemaphore.glSemaphoreParameterivNV(dxDoneSem, NVTimelineSemaphore.GL_SEMAPHORE_TYPE_NV, typeBuf);
					EXTSemaphoreWin32.glImportSemaphoreWin32HandleEXT(dxDoneSem, EXTSemaphoreWin32.GL_HANDLE_TYPE_D3D12_FENCE_EXT, d3dDxDoneHandle);
					checkGl("glImportSemaphoreWin32HandleEXT dxDone");
				}

				// 6. Create size-dependent swapchain backbuffer view + 4 shared textures + GL FBOs.
				if (!createSizedResources(stack, width, height)) {
					destroyInternal(true);
					return false;
				}

				glSrcFbo = ARBDirectStateAccess.glCreateFramebuffers();
				lastSrcTexId = 0;
				scratchAddr = MemoryUtil.nmemCalloc(1L, 16L);
				MemoryUtil.memPutInt(scratchAddr + 8L, EXTSemaphore.GL_LAYOUT_GENERAL_EXT);

				pCtxCopyRes = vtbl(d3dContext4, 47);
				pCtxFlush = vtbl(d3dContext4, 111);
				pCtxWait = vtbl(d3dContext4, 148);
				pCtxSignal = vtbl(d3dContext4, 147);
				pSwapPresent = vtbl(dxgiSwapChain, 8);
				pFenceGetCompletedValue = vtbl(d3dDxDoneFence, 8);

				ownerGlfwWindow = glfwWindow;
				parentHwnd = hwnd;
				curWidth = width;
				curHeight = height;
				renderSeq = 0L;
				nextToDxgi = 1L;
				enqueuedSeq.set(0L);
				presentedSeq.set(0L);
				for (int i = 0; i < RING; i++) {
					slotLastSeq[i] = 0L;
					slotGlSync[i] = 0L;
				}
				workerStop.set(false);
				workerFailed.set(false);
				workerParked.set(false);
				Thread t = new Thread(GlDxgiAsyncPresenter::workerLoop, "Ephemera-DxgiPresent");
				t.setDaemon(true);
				t.setPriority(Thread.MAX_PRIORITY);
				workerThread = t;
				t.start();
				initialized = true;
				String modeStr = SYNC_MODE == SYNC_SEM ? "sem" : (SYNC_MODE == SYNC_FENCE_BATCH ? "fence-batch" : "fence-flush");
				LOGGER.info("Enabled Windows async OpenGL->DXGI Flip-Model presenter ({}x{}, ring={}, maxQ={}, mode={}, LUID=0x{})",
					width, height, RING, MAX_QUEUED, modeStr, Long.toHexString(glLuid));
				return true;
			}
		} catch (Throwable t) {
			LOGGER.warn("OpenGL->DXGI async presenter init failed ({}); using stock WGL presentation", t.toString());
			destroyInternal(true);
			return false;
		}
	}

	private static boolean createSizedResources(MemoryStack stack, int width, int height) {
		long iidTex2D = makeGuid(stack, 0x6f15aaf2, 0xd208, 0x4e89, 0x9a, 0xb4, 0x48, 0x95, 0x35, 0xd3, 0x4f, 0x9c);
		long iidRes1 = makeGuid(stack, 0x30961379, 0x4609, 0x4a41, 0x99, 0x8e, 0x54, 0xfe, 0x56, 0x7e, 0xe0, 0xc1);
		PointerBuffer pp = stack.callocPointer(1);

		int hr = JNI.callPPPI(dxgiSwapChain, 0, iidTex2D, MemoryUtil.memAddress(pp), vtbl(dxgiSwapChain, 9));
		if (hr < 0) throw new IllegalStateException("SwapChain.GetBuffer hr=0x" + Integer.toHexString(hr));
		dxgiBackBuffer = pp.get(0);

		ByteBuffer texDesc = stack.calloc(44);
		texDesc.putInt(0, width);
		texDesc.putInt(4, height);
		texDesc.putInt(8, 1); // MipLevels
		texDesc.putInt(12, 1); // ArraySize
		texDesc.putInt(16, DXGI_FORMAT_R8G8B8A8_UNORM);
		texDesc.putInt(20, 1); // SampleDesc.Count
		texDesc.putInt(28, 0); // D3D11_USAGE_DEFAULT
		texDesc.putInt(32, D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET);
		texDesc.putInt(40, D3D11_RESOURCE_MISC_SHARED | D3D11_RESOURCE_MISC_SHARED_NTHANDLE);

		long allocSize = (long) width * (long) height * 4L;
		PointerBuffer pHandle = stack.callocPointer(1);
		for (int i = 0; i < RING; i++) {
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
			long ntHandle = pHandle.get(0);
			d3dSharedHandles[i] = ntHandle;

			int memObj = EXTMemoryObject.glCreateMemoryObjectsEXT();
			EXTMemoryObject.glMemoryObjectParameteriEXT(memObj, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, GL11.GL_TRUE);
			EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(memObj, allocSize, EXTMemoryObjectWin32.GL_HANDLE_TYPE_D3D11_IMAGE_EXT, ntHandle);
			checkGl("glImportMemoryWin32HandleEXT[" + i + "]");

			int tex = ARBDirectStateAccess.glCreateTextures(GL11.GL_TEXTURE_2D);
			ARBDirectStateAccess.glTextureParameteri(tex, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
			ARBDirectStateAccess.glTextureParameteri(tex, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			EXTMemoryObject.glTextureStorageMem2DEXT(tex, 1, GL11.GL_RGBA8, width, height, memObj, 0L);
			checkGl("glTextureStorageMem2DEXT[" + i + "]");

			int fbo = ARBDirectStateAccess.glCreateFramebuffers();
			ARBDirectStateAccess.glNamedFramebufferTexture(fbo, GL30.GL_COLOR_ATTACHMENT0, tex, 0);
			int status = ARBDirectStateAccess.glCheckNamedFramebufferStatus(fbo, GL30.GL_FRAMEBUFFER);
			if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
				throw new IllegalStateException("Shared FBO[" + i + "] incomplete: 0x" + Integer.toHexString(status));
			}
			glMemObjs[i] = memObj;
			glSharedTex[i] = tex;
			glSharedFbo[i] = fbo;
		}
		return true;
	}

	private static void releaseSizedResources() {
		for (int i = 0; i < RING; i++) {
			if (slotGlSync[i] != 0L) {
				GL32C.glDeleteSync(slotGlSync[i]);
				slotGlSync[i] = 0L;
			}
			if (glSharedFbo[i] != 0) {
				GL30.glDeleteFramebuffers(glSharedFbo[i]);
				glSharedFbo[i] = 0;
			}
			if (glSharedTex[i] != 0) {
				GL11.glDeleteTextures(glSharedTex[i]);
				glSharedTex[i] = 0;
			}
			if (glMemObjs[i] != 0) {
				EXTMemoryObject.glDeleteMemoryObjectsEXT(glMemObjs[i]);
				glMemObjs[i] = 0;
			}
			comRelease(d3dSharedTex[i]);
			d3dSharedTex[i] = 0L;
			if (d3dSharedHandles[i] != 0L && pCloseHandle != 0L) {
				JNI.callPI(d3dSharedHandles[i], pCloseHandle);
				d3dSharedHandles[i] = 0L;
			}
			slotLastSeq[i] = 0L;
		}
		comRelease(dxgiBackBuffer);
		dxgiBackBuffer = 0L;
	}

	private static boolean resize(int width, int height) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			drainPendingGlSyncs();
			drainWorker();
			// Ensure GPU has finished reading old shared textures before deleting them.
			GL11.glFinish();
			releaseSizedResources();
			ffiSetWindowPos(stack, childHwnd, 0L, 0, 0, width, height, SWP_NOZORDER | SWP_NOACTIVATE);
			int hr = ffiResizeBuffers(stack, dxgiSwapChain, SWAPCHAIN_BUFFERS, width, height,
				DXGI_FORMAT_R8G8B8A8_UNORM, DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING);
			if (hr < 0) {
				throw new IllegalStateException("ResizeBuffers hr=0x" + Integer.toHexString(hr));
			}
			if (!createSizedResources(stack, width, height)) {
				destroyInternal(true);
				return false;
			}
			curWidth = width;
			curHeight = height;
			return true;
		} catch (Throwable t) {
			LOGGER.warn("OpenGL->DXGI resize ({}x{}) failed ({}); falling back to stock WGL", width, height, t.toString());
			destroyInternal(true);
			return false;
		}
	}

	private static void workerLoop() {
		Win32DisplayRuntime.boostPresentLaneHighQoS();
		long cur = 0L;
		long lastSignaled = 0L;
		while (true) {
			long avail = enqueuedSeq.get();
			if (cur >= avail) {
				if (SYNC_MODE != SYNC_SEM && lastSignaled < cur) {
					int hr = JNI.callPPJI(d3dContext4, d3dDxDoneFence, cur, pCtxSignal);
					if (hr < 0) {
						workerFailed.set(true);
						presentedSeq.lazySet(enqueuedSeq.get());
						break;
					}
					JNI.callPV(d3dContext4, pCtxFlush);
					lastSignaled = cur;
				}
				if (workerStop.get()) {
					break;
				}
				long spinStart = System.nanoTime();
				int spins = 0;
				while (cur >= enqueuedSeq.get() && !workerStop.get()) {
					Thread.onSpinWait();
					if ((++spins & 31) == 0 && System.nanoTime() - spinStart >= WORKER_SPIN_NS) {
						workerParked.set(true);
						if (cur >= enqueuedSeq.get() && !workerStop.get()) {
							LockSupport.park(GlDxgiAsyncPresenter.class);
						}
						workerParked.set(false);
						break;
					}
				}
				continue;
			}
			cur++;
			int qIdx = (int) ((cur - 1L) & (RING - 1));
			int slot = queueSlots[qIdx];
			long seq = queueSeqs[qIdx];
			long tex = d3dSharedTex[slot];
			long back = dxgiBackBuffer;
			if (tex == 0L || back == 0L) {
				presentedSeq.lazySet(seq);
				continue;
			}
			long t0 = DIAG ? System.nanoTime() : 0L;
			int hr;
			if (SYNC_MODE == SYNC_SEM) {
				hr = JNI.callPPJI(d3dContext4, d3dGlDoneFence, seq, pCtxWait);
				if (hr < 0) {
					workerFailed.set(true);
					presentedSeq.lazySet(enqueuedSeq.get());
					break;
				}
				JNI.callPPPV(d3dContext4, back, tex, pCtxCopyRes);
				hr = JNI.callPPJI(d3dContext4, d3dDxDoneFence, seq, pCtxSignal);
				if (hr < 0) {
					workerFailed.set(true);
					presentedSeq.lazySet(enqueuedSeq.get());
					break;
				}
				lastSignaled = seq;
			} else {
				JNI.callPPPV(d3dContext4, back, tex, pCtxCopyRes);
				if ((seq & 3L) == 0L) {
					hr = JNI.callPPJI(d3dContext4, d3dDxDoneFence, seq, pCtxSignal);
					if (hr < 0) {
						workerFailed.set(true);
						presentedSeq.lazySet(enqueuedSeq.get());
						break;
					}
					lastSignaled = seq;
				}
			}
			long p0 = DIAG ? System.nanoTime() : 0L;
			if (DUMP_BMP_PATH != null && !bmpDumped && seq == 1500L) {
				bmpDumped = true;
				dumpBackbufferBmp(back, curWidth, curHeight, DUMP_BMP_PATH);
			}
			hr = JNI.callPI(dxgiSwapChain, 0, DXGI_PRESENT_ALLOW_TEARING, pSwapPresent);
			long p1 = DIAG ? System.nanoTime() : 0L;
			if (hr < 0) {
				workerFailed.set(true);
				presentedSeq.lazySet(enqueuedSeq.get());
				break;
			}
			presentedSeq.lazySet(seq);
			if (DIAG) {
				diagDxTotNs.addAndGet(p1 - t0);
				diagDxCopyNs.addAndGet(p0 - t0);
				diagDxPresNs.addAndGet(p1 - p0);
				diagDxFrames.incrementAndGet();
			}
		}
	}

	private static void destroyInternal(boolean permanent) {
		if (permanent) {
			permanentFallback = true;
		}
		Thread t = workerThread;
		if (t != null) {
			workerStop.set(true);
			LockSupport.unpark(t);
			try {
				t.join(500L);
			} catch (InterruptedException ignored) {
				Thread.currentThread().interrupt();
			}
			workerThread = null;
		}
		boolean hasGl = false;
		try {
			hasGl = GL.getCapabilities() != null;
		} catch (Throwable ignored) {
		}
		if (hasGl) {
			try {
				GL11.glFinish();
			} catch (Throwable ignored) {
			}
			releaseSizedResources();
			if (glSrcFbo != 0) {
				GL30.glDeleteFramebuffers(glSrcFbo);
				glSrcFbo = 0;
			}
			lastSrcTexId = 0;
			if (glDoneSem != 0) {
				EXTSemaphore.glDeleteSemaphoresEXT(glDoneSem);
				glDoneSem = 0;
			}
			if (dxDoneSem != 0) {
				EXTSemaphore.glDeleteSemaphoresEXT(dxDoneSem);
				dxDoneSem = 0;
			}
		} else {
			for (int i = 0; i < RING; i++) {
				comRelease(d3dSharedTex[i]);
				d3dSharedTex[i] = 0L;
				if (d3dSharedHandles[i] != 0L && pCloseHandle != 0L) {
					JNI.callPI(d3dSharedHandles[i], pCloseHandle);
					d3dSharedHandles[i] = 0L;
				}
			}
			comRelease(dxgiBackBuffer);
			dxgiBackBuffer = 0L;
		}
		if (scratchAddr != 0L) {
			MemoryUtil.nmemFree(scratchAddr);
			scratchAddr = 0L;
		}
		comRelease(d3dGlDoneFence); d3dGlDoneFence = 0L;
		comRelease(d3dDxDoneFence); d3dDxDoneFence = 0L;
		if (d3dGlDoneHandle != 0L && pCloseHandle != 0L) { JNI.callPI(d3dGlDoneHandle, pCloseHandle); d3dGlDoneHandle = 0L; }
		if (d3dDxDoneHandle != 0L && pCloseHandle != 0L) { JNI.callPI(d3dDxDoneHandle, pCloseHandle); d3dDxDoneHandle = 0L; }
		comRelease(dxgiSwapChain); dxgiSwapChain = 0L;
		comRelease(dxgiFactory5); dxgiFactory5 = 0L;
		comRelease(d3dContext4); d3dContext4 = 0L;
		comRelease(d3dContext); d3dContext = 0L;
		comRelease(d3dDevice5); d3dDevice5 = 0L;
		comRelease(d3dDevice); d3dDevice = 0L;
		if (childHwnd != 0L && pDestroyWindow != 0L) {
			JNI.callPI(childHwnd, pDestroyWindow);
			childHwnd = 0L;
		}
		childVisible = false;
		initialized = false;
		ownerGlfwWindow = 0L;
		parentHwnd = 0L;
		curWidth = 0;
		curHeight = 0;
	}

	private static void dumpBackbufferBmp(long backTex, int w, int h, String path) {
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
			// ID3D11DeviceContext::Map(pResource, Subresource, MapType=1(READ), MapFlags=0, pMappedResource) -> vtbl 14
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
				// D3D11 row 0 is top; BMP row 0 is bottom -> write y = h - 1 .. 0 into BMP rows 0 .. h - 1
				for (int y = 0; y < h; y++) {
					long srcRow = pData + (long) (h - 1 - y) * rowPitch;
					int dstRow = 54 + y * rowBytes;
					for (int x = 0; x < w; x++) {
						int rgba = MemoryUtil.memGetInt(srcRow + (long) x * 4L);
						out[dstRow + x * 3] = (byte) ((rgba >> 16) & 0xFF);     // B
						out[dstRow + x * 3 + 1] = (byte) ((rgba >> 8) & 0xFF);  // G
						out[dstRow + x * 3 + 2] = (byte) (rgba & 0xFF);         // R
					}
				}
				java.nio.file.Files.write(java.nio.file.Path.of(path), out);
				LOGGER.info("Dumped D3D11 DXGI backbuffer ({}x{}) to {}", w, h, path);
			} finally {
				JNI.callPPV(d3dContext4, staging, 0, vtbl(d3dContext4, 15)); // Unmap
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

	private static void checkGl(String where) {
		int err = GL11.glGetError();
		if (err != GL11.GL_NO_ERROR) {
			throw new IllegalStateException("GL error 0x" + Integer.toHexString(err) + " at " + where);
		}
	}

	private static long ffiPtr(MemoryStack stack, long val) {
		return MemoryUtil.memAddress(stack.pointers(val));
	}

	private static long ffiI32(MemoryStack stack, int val) {
		return MemoryUtil.memAddress(stack.ints(val));
	}

	private static long ffiU64(MemoryStack stack, long val) {
		return MemoryUtil.memAddress(stack.longs(val));
	}

	private static int ffiCallInt(MemoryStack stack, long fn, long[] types, long[] values) {
		FFICIF cif = FFICIF.calloc(stack);
		PointerBuffer pTypes = stack.mallocPointer(types.length);
		PointerBuffer pVals = stack.mallocPointer(values.length);
		for (int i = 0; i < types.length; i++) {
			pTypes.put(i, types[i]);
			pVals.put(i, values[i]);
		}
		int status = LibFFI.ffi_prep_cif(cif, LibFFI.FFI_DEFAULT_ABI, LibFFI.ffi_type_sint32, pTypes);
		if (status != LibFFI.FFI_OK) {
			throw new IllegalStateException("ffi_prep_cif failed: " + status);
		}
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
		if (status != LibFFI.FFI_OK) {
			throw new IllegalStateException("ffi_prep_cif failed: " + status);
		}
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
			long pDesc, long pFsDesc, long pRestrict, long ppSwapChain) {
		long p = LibFFI.ffi_type_pointer.address();
		return ffiCallInt(stack, vtbl(factory, 15),
			new long[]{p, p, p, p, p, p, p},
			new long[]{ffiPtr(stack, factory), ffiPtr(stack, dev), ffiPtr(stack, hwnd),
				ffiPtr(stack, pDesc), ffiPtr(stack, pFsDesc), ffiPtr(stack, pRestrict), ffiPtr(stack, ppSwapChain)});
	}

	private static int ffiResizeBuffers(MemoryStack stack, long swapChain, int bufCount, int w, int h, int fmt, int flags) {
		long p = LibFFI.ffi_type_pointer.address();
		long u = LibFFI.ffi_type_uint32.address();
		return ffiCallInt(stack, vtbl(swapChain, 13),
			new long[]{p, u, u, u, u, u},
			new long[]{ffiPtr(stack, swapChain), ffiI32(stack, bufCount), ffiI32(stack, w),
				ffiI32(stack, h), ffiI32(stack, fmt), ffiI32(stack, flags)});
	}

	private static int ffiCreateFence(MemoryStack stack, long dev5, long initVal, int flags, long riid, long ppFence) {
		long p = LibFFI.ffi_type_pointer.address();
		long u = LibFFI.ffi_type_uint32.address();
		long q = LibFFI.ffi_type_uint64.address();
		return ffiCallInt(stack, vtbl(dev5, 68),
			new long[]{p, q, u, p, p},
			new long[]{ffiPtr(stack, dev5), ffiU64(stack, initVal), ffiI32(stack, flags), ffiPtr(stack, riid), ffiPtr(stack, ppFence)});
	}

	private static int ffiCreateSharedHandle(MemoryStack stack, long comObj, long fn, long pAttr, int access, long name, long pHandle) {
		long p = LibFFI.ffi_type_pointer.address();
		long u = LibFFI.ffi_type_uint32.address();
		return ffiCallInt(stack, fn,
			new long[]{p, p, u, p, p},
			new long[]{ffiPtr(stack, comObj), ffiPtr(stack, pAttr), ffiI32(stack, access), ffiPtr(stack, name), ffiPtr(stack, pHandle)});
	}
}
