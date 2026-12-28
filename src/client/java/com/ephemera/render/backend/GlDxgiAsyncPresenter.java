package com.ephemera.render.backend;

import com.ephemera.core.render.GlVendor;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.render.pacing.CaptureOptimizationService;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import java.nio.ByteBuffer;
import org.lwjgl.opengl.ARBDirectStateAccess;
import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.EXTMemoryObjectWin32;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.Platform;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Windows asynchronous OpenGL-to-DXGI Flip-Model presenter built on {@link Win32DxgiFlipCore}.
 *
 * <p>Blits each completed uncapped OpenGL frame (Y-flipped) into a resolution-scaled ring (8 slots
 * up to 1440p, 4 slots at 4K+) of shared {@code ID3D11Texture2D} surfaces imported via
 * {@code GL_EXT_memory_object_win32} ({@code GL_HANDLE_TYPE_D3D11_IMAGE_EXT}), tracks GPU blit
 * completion via standard OpenGL {@code glFenceSync}/{@code glClientWaitSync}, and hands off
 * strictly 1:1 in FIFO order to {@code Ephemera-DxgiPresent} for {@code CopyResource} +
 * {@code DXGI_SWAP_EFFECT_FLIP_DISCARD} ({@code DXGI_PRESENT_ALLOW_TEARING}) presentation on a
 * {@code WS_DISABLED} child HWND.
 *
 * <p>Defaults on for modern discrete Windows Radeon RX drivers. Other AMD GPUs can opt in via
 * {@code -Dephemera.gl.dxgiPresent=true} (other vendors via
 * {@code -Dephemera.gl.dxgiPresent=force}) with automatic low-FPS latency tightening, explicit
 * quiesce drains on resize/fallback, and instant live fallback to stock WGL {@code glfwSwapBuffers}.
 */
public final class GlDxgiAsyncPresenter {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/GlDxgi");
	private static final String PROP = System.getProperty("ephemera.gl.dxgiPresent");
	private static final boolean HARDWARE_DEFAULT = Platform.get() == Platform.WINDOWS && PROP == null;
	private static int defaultEligible;
	private static final boolean ENABLED = Platform.get() == Platform.WINDOWS && com.ephemera.core.pacing.DxgiOwnershipPolicy.isRequested(PROP);
	private static final boolean AUTO = Platform.get() == Platform.WINDOWS && "auto".equalsIgnoreCase(PROP);
	private static boolean qualified;
	private static final boolean FORCE_ALL_VENDORS = "force".equalsIgnoreCase(PROP);
	private static final boolean FLUSH_EVERY_FRAME = "fence-flush".equalsIgnoreCase(System.getProperty("ephemera.gl.dxgiSyncMode"));
	private static final int MAX_QUEUED_PROP = Integer.getInteger("ephemera.gl.dxgiMaxQueued", 5);
	private static final int BATCH_FLUSH_DEPTH = Math.max(1, Math.min(7, Integer.getInteger("ephemera.gl.dxgiBatchDepth", 1)));
	private static final boolean DIAG = Boolean.getBoolean("ephemera.diag.gl");
	private static final long PROMPT_DISPLAY_DRAIN_MAX_NS = 6_000_000L;
	private static final long GL_FENCE_DRAIN_DEADLINE_NS = 500_000_000L;
	private static final long CLOCK_JUMP_THRESHOLD_NS = 1_000_000_000L;
	private static final int MAX_CLOCK_JUMP_FORGIVENESS = 2;

	// State owned strictly by the OpenGL render thread.
	private static boolean permanentFallback;
	private static boolean owningCurrentFrame;
	private static Win32DxgiFlipCore core;
	private static long ownerWindow;

	private static int[] glMemObjs;
	private static int[] glSharedTex;
	private static int[] glSharedFbo;
	private static long[] slotLastSeq;
	private static long[] slotGlSync;
	private static long[] slotPriorSubmitIdx;
	private static long completedPriorSubmitIdx;
	private static int glSrcFbo;
	private static Object lastSrcTexOwner;
	private static int lastSrcTexId;

	private static long renderSeq;
	private static long nextToDxgi = 1L;
	// Render-thread-only scratch state for zero-allocation awaitSlotReady spin callback.
	private static Win32DxgiFlipCore spinCore;
	private static boolean spinOk;
	private static boolean spinFlushedOnce;
	private static boolean spinForceFlushed;
	private static int spinCalls;
	private static final Runnable SPIN_POLL_HOOK = GlDxgiAsyncPresenter::onAwaitSlotSpin;

	// Optional diagnostics
	private static long diagLastReportNs;
	private static long diagFrames;
	private static long diagGlWaitNs;
	private static long diagGlBlitNs;
	private static long diagGlFenceNs;

	private GlDxgiAsyncPresenter() {}

	public static boolean isRequested() {
		// The input pump can initialize before the GL context. Polling still requires actual ownership.
		return HARDWARE_DEFAULT || ENABLED || AUTO;
	}

	public static boolean isAutoTrial() {
		return AUTO && !permanentFallback;
	}

	public static void qualifyAutoTrial() {
		if (isAutoTrial() && !qualified) {
			qualified = true;
			LOGGER.info("OpenGL DXGI auto trial qualified after repeated slow native swaps");
		}
	}

	public static boolean isEnabled() {
		if (permanentFallback) return false;
		if (!HARDWARE_DEFAULT) return ENABLED || (AUTO && qualified);
		// Called only from the GL presentation path, with its context current.
		if (defaultEligible == 0) {
			String vendor = GL11.glGetString(GL11.GL_VENDOR);
			String renderer = GL11.glGetString(GL11.GL_RENDERER);
			defaultEligible = com.ephemera.core.pacing.DxgiOwnershipPolicy.glDefault(PROP, vendor, renderer) ? 1 : -1;
		}
		return defaultEligible > 0;
	}

	public static boolean isActive() {
		Win32DxgiFlipCore c = core;
		return c != null && !permanentFallback && !c.hasFailed();
	}

	/** True only when the current/most recent frame is actively presenting through DXGI. */
	public static boolean ownsCurrentFrame() {
		return isActive() && owningCurrentFrame;
	}

	/** Highest prior {@code GlCommandEncoder.submit()} index proven complete by a signaled DXGI blit fence. */
	public static long completedPriorSubmitIndex() {
		return completedPriorSubmitIdx;
	}

	/** Require fresh native swap evidence before the next automatic takeover. */
	public static void resetAutoTrial() {
		qualified = false;
	}
	/** Marks the current frame as taking the native WGL path and disarms any pending DXGI show. */
	public static void noteNativeFrame() {
		if (owningCurrentFrame) resetAutoTrial();
		owningCurrentFrame = false;
		Win32DxgiFlipCore c = core;
		if (c != null) {
			c.disarmDeferredShow();
		}
	}

	/** True when the child HWND is visible or queued DXGI frames still need draining before WGL owns the window. */
	public static boolean needsDrainForNative() {
		Win32DxgiFlipCore c = core;
		return c != null && (c.isChildVisible() || nextToDxgi <= renderSeq || c.presentedSeq() < renderSeq);
	}

	public static boolean isChildVisible() {
		Win32DxgiFlipCore c = core;
		return c != null && c.isChildVisible();
	}

	/** Invalidates cached source texture attachment on world unload / resource reload. */
	public static void invalidateSourceBinding() {
		lastSrcTexOwner = null;
		lastSrcTexId = 0;
	}

	/** Polls completed OpenGL frame fences early (e.g. at frame start) so DXGI never starves. */
	public static void pollReadyFrames() {
		Win32DxgiFlipCore c = core;
		if (c == null || permanentFallback || c.hasFailed()) {
			return;
		}
		if (!pollReadyFramesInternal(c, false)) {
			LOGGER.warn("OpenGL fence polling failed; falling back to stock WGL SwapBuffers");
			destroyInternal(true, true);
			return;
		}
		c.syncChildVisibility();
	}

	/**
	 * Attempts to blit the completed OpenGL color texture into the next shared DXGI slot and
	 * queue it 1:1 to {@code Ephemera-DxgiPresent}.
	 *
	 * @param srcTexOwner unique owner object (e.g. {@code GlTexture}) to detect GL texture-ID reuse
	 */
	public static boolean tryBlitAndQueue(long windowHandle, Object srcTexOwner, int glColorTexId,
			int texW, int texH, int swapW, int swapH, boolean uncapped, boolean exclusiveFullscreen) {
		return tryBlitAndQueue(windowHandle, srcTexOwner, glColorTexId, texW, texH, swapW, swapH,
			uncapped, exclusiveFullscreen, 0L);
	}

	/**
	 * Attempts to blit the completed OpenGL color texture into the next shared DXGI slot and
	 * queue it 1:1 to {@code Ephemera-DxgiPresent}.
	 *
	 * @param srcTexOwner unique owner object (e.g. {@code GlTexture}) to detect GL texture-ID reuse
	 * @param priorSubmitIdx highest {@code GlCommandEncoder.submit()} index guaranteed earlier in GL FIFO order
	 */
	public static boolean tryBlitAndQueue(long windowHandle, Object srcTexOwner, int glColorTexId,
			int texW, int texH, int swapW, int swapH, boolean uncapped, boolean exclusiveFullscreen,
			long priorSubmitIdx) {
		return tryBlitAndQueue(windowHandle, srcTexOwner, glColorTexId, texW, texH, swapW, swapH,
			uncapped, exclusiveFullscreen, priorSubmitIdx, false);
	}

	/**
	 * Attempts to blit the completed OpenGL color texture into the next shared DXGI slot and
	 * queue it 1:1 to {@code Ephemera-DxgiPresent}. When {@code promptDisplay} is {@code true}
	 * (sticky DXGI during transient menu/loading/disconnect/pause/unfocused frames), flushes and
	 * performs a brief bounded non-fatal drain so the frame appears on screen immediately.
	 */
	public static boolean tryBlitAndQueue(long windowHandle, Object srcTexOwner, int glColorTexId,
			int texW, int texH, int swapW, int swapH, boolean uncapped, boolean exclusiveFullscreen,
			long priorSubmitIdx, boolean promptDisplay) {
		if (!isEnabled()) {
			owningCurrentFrame = false;
			return false;
		}
		if (!uncapped || exclusiveFullscreen || windowHandle == 0L || glColorTexId <= 0 || srcTexOwner == null
			|| swapW <= 0 || swapH <= 0 || texW != swapW || texH != swapH
			|| CaptureOptimizationService.isCaptureActive()) {
			noteNativeFrame();
			return false;
		}
		Win32DxgiFlipCore c = core;
		if (c != null && c.hasFailed()) {
			LOGGER.warn("Ephemera-DxgiPresent (OpenGL) failed ({}); falling back to stock WGL", c.failureReason());
			destroyInternal(true, true);
			return false;
		}
		if (c == null || ownerWindow != windowHandle || c.ringSize() != Win32DxgiFlipCore.chooseRingSize(swapW, swapH)) {
			if (!initForWindow(windowHandle, swapW, swapH)) {
				return false;
			}
			c = core;
		} else if (c.width() != swapW || c.height() != swapH) {
			if (!resize(swapW, swapH)) {
				return false;
			}
			c = core;
		}

		int ringMask = c.ringMask();
		int maxQueued = Math.max(2, Math.min(c.ringSize() - 1, MAX_QUEUED_PROP));
		long seq = renderSeq + 1L;
		int slot = (int) ((seq - 1L) & ringMask);
		long prevSeq = slotLastSeq[slot];

		long waitStart = DIAG ? System.nanoTime() : 0L;
		if (!pollReadyFramesInternal(c, false)) {
			destroyInternal(true, true);
			return false;
		}
		long neededFence = c.coveringFenceFor(prevSeq);
		if (neededFence > 0L && nextToDxgi <= neededFence) {
			if (!drainGlSyncsThrough(c, neededFence)) {
				destroyInternal(true, true);
				return false;
			}
		}

		spinCore = c;
		spinOk = true;
		spinFlushedOnce = false;
		spinForceFlushed = false;
		spinCalls = 0;
		boolean ready = c.awaitSlotReady(seq, prevSeq, maxQueued, SPIN_POLL_HOOK);
		spinCore = null;
		if (FrameStallDiagnostics.isEnabled() && c.lastWaitStallPhase() >= 0) {
			FrameStallDiagnostics.recordDxgiWorkerStall(
				Win32DxgiFlipCore.workerPhaseName(c.lastWaitStallPhase()), c.lastWaitStallNs(), c.lastWaitStallSeq());
			FrameStallDiagnostics.recordGlQueue(c.stalledDepth(), c.stalledLimit(), c.stalledLatency(),
				c.stalledTarget(), (int) (renderSeq - nextToDxgi + 1L));
		}
		if (!ready || !spinOk) {
			LOGGER.warn("OpenGL->DXGI backpressure failed ({}); falling back to stock WGL", c.failureReason());
			destroyInternal(true, true);
			return false;
		}
		if (DIAG) {
			diagGlWaitNs += System.nanoTime() - waitStart;
		}

		long tBlit0 = DIAG ? System.nanoTime() : 0L;
		if (lastSrcTexOwner != srcTexOwner || lastSrcTexId != glColorTexId) {
			ARBDirectStateAccess.glNamedFramebufferTexture(glSrcFbo, GL30.GL_COLOR_ATTACHMENT0, glColorTexId, 0);
			lastSrcTexOwner = srcTexOwner;
			lastSrcTexId = glColorTexId;
		}
		// Y-flipped GPU blit: OpenGL bottom-left origin -> D3D11 top-left origin.
		ARBDirectStateAccess.glBlitNamedFramebuffer(glSrcFbo, glSharedFbo[slot],
			0, 0, swapW, swapH,
			0, swapH, swapW, 0,
			GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
		long tFence0 = DIAG ? System.nanoTime() : 0L;

		long sync = GL32C.glFenceSync(GL32C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
		if (sync == 0L) {
			LOGGER.warn("glFenceSync returned 0; falling back to stock WGL");
			destroyInternal(true);
			return false;
		}
		renderSeq = seq;
		slotGlSync[slot] = sync;
		slotLastSeq[slot] = seq;
		slotPriorSubmitIdx[slot] = priorSubmitIdx;
		owningCurrentFrame = true;
		c.armShowAfter(seq);

		// Always flush when no prior GL frame is still in flight, in low-FPS mode, or on sticky
		// prompt-display frames so the newest frame reaches the GPU immediately.
		boolean flushNow = FLUSH_EVERY_FRAME || promptDisplay || c.isLowFpsMode() || nextToDxgi == seq;
		if (flushNow) {
			GL11.glFlush();
		}
		if (!pollReadyFramesInternal(c, !flushNow)) {
			destroyInternal(true, true);
			return false;
		}
		if (promptDisplay) {
			drainPromptDisplayBriefly(c, seq);
		}
		c.syncChildVisibility();

		if (DIAG) {
			long now = System.nanoTime();
			diagGlBlitNs += tFence0 - tBlit0;
			diagGlFenceNs += now - tFence0;
			diagFrames++;
			if (diagLastReportNs == 0L) {
				diagLastReportNs = now;
			} else if (now - diagLastReportNs >= 2_000_000_000L) {
				long elapsed = now - diagLastReportNs;
				long f = diagFrames;
				long[] dx = c.consumeDiagTotals();
				long df = dx[0];
				LOGGER.info("GlDxgiDiag: fps={} glWait={}us [blit={}us fence={}us] dxTot={}us [copy={}us pres={}us] (rendered={} presented={} fence={})",
					String.format("%.1f", f * 1e9 / elapsed),
					f > 0 ? diagGlWaitNs / f / 1000L : 0L,
					f > 0 ? diagGlBlitNs / f / 1000L : 0L,
					f > 0 ? diagGlFenceNs / f / 1000L : 0L,
					df > 0 ? dx[1] / df / 1000L : 0L,
					df > 0 ? dx[3] / df / 1000L : 0L,
					df > 0 ? dx[4] / df / 1000L : 0L,
					renderSeq, c.presentedSeq(), c.completedD3dFence());
				diagLastReportNs = now;
				diagFrames = 0L;
				diagGlWaitNs = 0L;
				diagGlBlitNs = 0L;
				diagGlFenceNs = 0L;
			}
		}
		return true;
	}

	/**
	 * Brief non-fatal drain for sticky DXGI transient frames on OpenGL so menu/loading/disconnect
	 * screens promote and present immediately without triggering fallback on timeout.
	 */
	private static void drainPromptDisplayBriefly(Win32DxgiFlipCore c, long targetSeq) {
		if (c == null || c.hasFailed() || targetSeq <= 0L) {
			return;
		}
		long deadline = System.nanoTime() + PROMPT_DISPLAY_DRAIN_MAX_NS;
		int ringMask = c.ringMask();
		while (nextToDxgi <= targetSeq && nextToDxgi <= renderSeq) {
			long rem = deadline - System.nanoTime();
			if (rem <= 0L) {
				return;
			}
			int ks = (int) ((nextToDxgi - 1L) & ringMask);
			long sync = slotGlSync[ks];
			if (sync == 0L) {
				return;
			}
			int res = GL32C.glClientWaitSync(sync, GL32C.GL_SYNC_FLUSH_COMMANDS_BIT, Math.min(rem, 1_500_000L));
			if (res == GL32C.GL_ALREADY_SIGNALED || res == GL32C.GL_CONDITION_SATISFIED) {
				GL32C.glDeleteSync(sync);
				slotGlSync[ks] = 0L;
				long prior = slotPriorSubmitIdx[ks];
				if (prior > completedPriorSubmitIdx) {
					completedPriorSubmitIdx = prior;
				}
				c.enqueue(ks, nextToDxgi, 0L);
				nextToDxgi++;
			} else if (res == GL32C.GL_TIMEOUT_EXPIRED) {
				Thread.onSpinWait();
			} else {
				return;
			}
		}
		long rem = deadline - System.nanoTime();
		if (nextToDxgi > targetSeq && rem > 0L) {
			c.drainPresentedBriefly(targetSeq, rem);
		}
	}

	/** Hides the DXGI child window immediately, then drains queued frames so stock WGL/SDL swap runs uncovered. */
	public static void hideAndDrain() {
		resetAutoTrial();
		owningCurrentFrame = false;
		Win32DxgiFlipCore c = core;
		if (c == null) {
			return;
		}
		// Hide child HWND FIRST so DWM releases Independent Flip before WGL/SDL swaps on the parent.
		c.disarmDeferredShow();
		c.showChildNow(false);
		invalidateSourceBinding();
		boolean ok = false;
		Throwable drainErr = null;
		try {
			ok = drainGlSyncsThrough(c, renderSeq) && c.quiesceAndDrain(renderSeq);
		} catch (Throwable t) {
			drainErr = t;
		} finally {
			// Defensive re-hide even if draining throws unexpectedly.
			c.showChildNow(false);
		}
		if (drainErr != null) {
			LOGGER.warn("OpenGL->DXGI drain threw ({}); disabling DXGI presenter", drainErr.toString());
			destroyInternal(true, true);
			if (drainErr instanceof RuntimeException re) throw re;
			if (drainErr instanceof Error e) throw e;
			throw new IllegalStateException("OpenGL->DXGI drain failed", drainErr);
		}
		if (!ok) {
			LOGGER.warn("OpenGL->DXGI drain failed ({}); disabling DXGI presenter", c.failureReason());
			destroyInternal(true, true);
		}
	}

	/** Full shutdown cleanup (safe to call from {@code GlSurface.close()} or window destroy). */
	public static void destroy() {
		qualified = false;
		destroyInternal(false);
	}

	private static void onAwaitSlotSpin() {
		Win32DxgiFlipCore c = spinCore;
		if (c != null && nextToDxgi <= renderSeq) {
			boolean batchFlush = !spinFlushedOnce && !FLUSH_EVERY_FRAME;
			spinFlushedOnce = true;
			// Only force-flush a single pending frame if we actually spin past the first callback (~60 us),
			// avoiding premature driver flushes on fast frames while breaking any single-frame unflushed stall.
			boolean forceFlush = !spinForceFlushed && !FLUSH_EVERY_FRAME && ++spinCalls >= 2;
			if (forceFlush) {
				spinForceFlushed = true;
			}
			if (!pollReadyFramesInternal(c, batchFlush, forceFlush)) {
				spinOk = false;
			}
		}
	}

	private static boolean pollReadyFramesInternal(Win32DxgiFlipCore c, boolean batchFlush) {
		return pollReadyFramesInternal(c, batchFlush, false);
	}

	private static boolean pollReadyFramesInternal(Win32DxgiFlipCore c, boolean batchFlush, boolean forceFlush) {
		int ringMask = c.ringMask();
		boolean flushed = false;
		while (nextToDxgi <= renderSeq) {
			int ks = (int) ((nextToDxgi - 1L) & ringMask);
			long sync = slotGlSync[ks];
			if (sync == 0L) {
				return false;
			}
			int flags = ((forceFlush && !flushed) || c.isLowFpsMode()
					|| (batchFlush && (renderSeq - nextToDxgi >= BATCH_FLUSH_DEPTH)))
				? GL32C.GL_SYNC_FLUSH_COMMANDS_BIT : 0;
			if (flags != 0) {
				flushed = true;
			}
			int res = GL32C.glClientWaitSync(sync, flags, 0L);
			if (res == GL32C.GL_ALREADY_SIGNALED || res == GL32C.GL_CONDITION_SATISFIED) {
				GL32C.glDeleteSync(sync);
				slotGlSync[ks] = 0L;
				long prior = slotPriorSubmitIdx[ks];
				if (prior > completedPriorSubmitIdx) {
					completedPriorSubmitIdx = prior;
				}
				c.enqueue(ks, nextToDxgi, 0L);
				nextToDxgi++;
			} else if (res == GL32C.GL_TIMEOUT_EXPIRED) {
				break;
			} else {
				// GL_WAIT_FAILED or unknown error: never publish an unverified texture.
				return false;
			}
		}
		return true;
	}

	private static boolean drainGlSyncsThrough(Win32DxgiFlipCore c, long targetSeq) {
		int ringMask = c.ringMask();
		long accountedNs = 0L;
		int clockJumps = 0;
		while (nextToDxgi <= targetSeq && nextToDxgi <= renderSeq) {
			int ks = (int) ((nextToDxgi - 1L) & ringMask);
			long sync = slotGlSync[ks];
			if (sync == 0L) {
				return false;
			}
			long remaining = GL_FENCE_DRAIN_DEADLINE_NS - accountedNs;
			if (remaining <= 0L) {
				return false;
			}
			long slice = Math.min(remaining, 100_000_000L);
			long t0 = System.nanoTime();
			int res = GL32C.glClientWaitSync(sync, GL32C.GL_SYNC_FLUSH_COMMANDS_BIT, slice);
			long step = Math.max(0L, System.nanoTime() - t0);
			if (step > CLOCK_JUMP_THRESHOLD_NS && clockJumps < MAX_CLOCK_JUMP_FORGIVENESS) {
				clockJumps++;
				accountedNs += slice;
			} else {
				accountedNs += res == GL32C.GL_TIMEOUT_EXPIRED ? Math.max(slice, step) : step;
			}
			if (res == GL32C.GL_ALREADY_SIGNALED || res == GL32C.GL_CONDITION_SATISFIED) {
				GL32C.glDeleteSync(sync);
				slotGlSync[ks] = 0L;
				long prior = slotPriorSubmitIdx[ks];
				if (prior > completedPriorSubmitIdx) {
					completedPriorSubmitIdx = prior;
				}
				c.enqueue(ks, nextToDxgi, 0L);
				nextToDxgi++;
			} else if (res == GL32C.GL_TIMEOUT_EXPIRED) {
				continue;
			} else {
				return false;
			}
		}
		return true;
	}

	private static boolean initForWindow(long windowHandle, int width, int height) {
		if (permanentFallback) {
			return false;
		}
		if (!Win32DxgiFlipCore.ensureLibraries()) {
			permanentFallback = true;
			return false;
		}
		try {
			GLCapabilities caps = GL.getCapabilities();
			boolean hasDsa = caps != null && (caps.OpenGL45 || caps.GL_ARB_direct_state_access);
			if (caps == null || !hasDsa || !caps.GL_EXT_memory_object || !caps.GL_EXT_memory_object_win32) {
				LOGGER.info("OpenGL DXGI async presenter unavailable (dsa={}, memObj={}, memWin32={})",
					hasDsa, caps != null && caps.GL_EXT_memory_object, caps != null && caps.GL_EXT_memory_object_win32);
				permanentFallback = true;
				return false;
			}
			String vendor = GL11.glGetString(GL11.GL_VENDOR);
			if (!FORCE_ALL_VENDORS && !GlVendor.isAmdOrAtiVendor(vendor)) {
				LOGGER.info("OpenGL DXGI fence-batch presenter deferred on non-AMD vendor '{}' (pass -Dephemera.gl.dxgiPresent=force to test)", vendor);
				permanentFallback = true;
				return false;
			}
			long hwnd = RenderPlatform.nativeWindowHandle(windowHandle);
			if (hwnd == 0L) {
				permanentFallback = true;
				return false;
			}
			if (core != null || glSharedTex != null || glMemObjs != null || glSrcFbo != 0) {
				destroyInternal(false);
				if (permanentFallback) {
					return false;
				}
			}

			drainGlErrors();
			long glLuid;
			try (MemoryStack stack = MemoryStack.stackPush()) {
				ByteBuffer glLuidBuf = stack.calloc(8);
				EXTMemoryObject.glGetUnsignedBytevEXT(EXTMemoryObjectWin32.GL_DEVICE_LUID_EXT, glLuidBuf);
				int luidErr = GL11.glGetError();
				if (luidErr != GL11.GL_NO_ERROR) {
					LOGGER.info("GL_DEVICE_LUID_EXT query failed (err=0x{}); using stock WGL presentation",
						Integer.toHexString(luidErr));
					permanentFallback = true;
					return false;
				}
				glLuid = glLuidBuf.getLong(0);
				if (glLuid == 0L) {
					LOGGER.info("GL_DEVICE_LUID_EXT returned 0; using stock WGL presentation");
					permanentFallback = true;
					return false;
				}
			}

			core = new Win32DxgiFlipCore("OpenGL", hwnd, glLuid, width, height, DIAG, null);
			int ring = core.ringSize();
			glMemObjs = new int[ring];
			glSharedTex = new int[ring];
			glSharedFbo = new int[ring];
			slotLastSeq = new long[ring];
			slotGlSync = new long[ring];
			slotPriorSubmitIdx = new long[ring];
			completedPriorSubmitIdx = 0L;

			importSharedTextures(core, width, height);

			glSrcFbo = ARBDirectStateAccess.glCreateFramebuffers();
			checkGl("glCreateFramebuffers src");
			invalidateSourceBinding();
			ownerWindow = windowHandle;
			renderSeq = 0L;
			nextToDxgi = 1L;

			LOGGER.info("Enabled Windows async OpenGL->DXGI Flip-Model presenter ({}x{}, ring={}, maxQ={}, sigInt={}, sigBeforePres={}, gpuPrio={}, mode={}, LUID=0x{})",
				width, height, ring, Math.max(2, Math.min(ring - 1, MAX_QUEUED_PROP)),
				core.signalInterval(), core.signalBeforePresent(),
				core.gpuPriorityVerified() ? core.appliedGpuPriority() : "default",
				FLUSH_EVERY_FRAME ? "fence-flush" : "fence-batch", Long.toHexString(glLuid));
			return true;
		} catch (Throwable t) {
			LOGGER.warn("OpenGL->DXGI async presenter init failed ({}); using stock WGL presentation", t.toString());
			destroyInternal(true);
			return false;
		}
	}

	private static void importSharedTextures(Win32DxgiFlipCore c, int width, int height) {
		drainGlErrors();
		int ring = c.ringSize();
		// EXT_external_objects_win32 specifies zero for compatibility when importing
		// dedicated D3D11 images. The handle already describes the tiled allocation.
		long allocSize = "NVIDIA Corporation".equals(GL11.glGetString(GL11.GL_VENDOR))
			? 0L : (long) width * (long) height * 4L;
		for (int i = 0; i < ring; i++) {
			long ntHandle = c.sharedHandle(i);
			int memObj = EXTMemoryObject.glCreateMemoryObjectsEXT();
			glMemObjs[i] = memObj; // register immediately so partial-init teardown frees cleanly
			EXTMemoryObject.glMemoryObjectParameteriEXT(memObj, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, GL11.GL_TRUE);
			EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(memObj, allocSize, EXTMemoryObjectWin32.GL_HANDLE_TYPE_D3D11_IMAGE_EXT, ntHandle);
			checkGl("glImportMemoryWin32HandleEXT[" + i + "]");

			int tex = ARBDirectStateAccess.glCreateTextures(GL11.GL_TEXTURE_2D);
			glSharedTex[i] = tex;
			ARBDirectStateAccess.glTextureParameteri(tex, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
			ARBDirectStateAccess.glTextureParameteri(tex, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			EXTMemoryObject.glTextureStorageMem2DEXT(tex, 1, GL11.GL_RGBA8, width, height, memObj, 0L);
			checkGl("glTextureStorageMem2DEXT[" + i + "]");

			int fbo = ARBDirectStateAccess.glCreateFramebuffers();
			glSharedFbo[i] = fbo;
			ARBDirectStateAccess.glNamedFramebufferTexture(fbo, GL30.GL_COLOR_ATTACHMENT0, tex, 0);
			int status = ARBDirectStateAccess.glCheckNamedFramebufferStatus(fbo, GL30.GL_FRAMEBUFFER);
			if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
				throw new IllegalStateException("Shared FBO[" + i + "] incomplete: 0x" + Integer.toHexString(status));
			}
		}
	}

	private static void releaseGlImports() {
		if (slotGlSync != null) {
			for (int i = 0; i < slotGlSync.length; i++) {
				if (slotGlSync[i] != 0L) {
					GL32C.glDeleteSync(slotGlSync[i]);
					slotGlSync[i] = 0L;
				}
			}
		}
		if (glSharedFbo != null) {
			for (int i = 0; i < glSharedFbo.length; i++) {
				if (glSharedFbo[i] != 0) {
					GL30.glDeleteFramebuffers(glSharedFbo[i]);
					glSharedFbo[i] = 0;
				}
			}
		}
		if (glSharedTex != null) {
			for (int i = 0; i < glSharedTex.length; i++) {
				if (glSharedTex[i] != 0) {
					GL11.glDeleteTextures(glSharedTex[i]);
					glSharedTex[i] = 0;
				}
			}
		}
		if (glMemObjs != null) {
			for (int i = 0; i < glMemObjs.length; i++) {
				if (glMemObjs[i] != 0) {
					EXTMemoryObject.glDeleteMemoryObjectsEXT(glMemObjs[i]);
					glMemObjs[i] = 0;
				}
			}
		}
		if (slotLastSeq != null) {
			for (int i = 0; i < slotLastSeq.length; i++) {
				slotLastSeq[i] = 0L;
				if (slotPriorSubmitIdx != null) {
					slotPriorSubmitIdx[i] = 0L;
				}
			}
		}
		invalidateSourceBinding();
	}

	private static boolean resize(int width, int height) {
		Win32DxgiFlipCore c = core;
		if (c == null) {
			return false;
		}
		boolean glDrained = false;
		try {
			if (!drainGlSyncsThrough(c, renderSeq) || !c.quiesceAndDrain(renderSeq)) {
				throw new IllegalStateException("Quiesce before resize failed: " + c.failureReason());
			}
			// Both GL and D3D11 are now 100% drained; release old GL imports, resize D3D11, re-import.
			GL11.glFinish();
			glDrained = true;
			releaseGlImports();
			c.resizeAfterQuiesce(width, height);
			importSharedTextures(c, width, height);
			return true;
		} catch (Throwable t) {
			LOGGER.warn("OpenGL->DXGI resize ({}x{}) failed ({}); falling back to stock WGL", width, height, t.toString());
			destroyInternal(true, !glDrained);
			return false;
		}
	}

	private static void destroyInternal(boolean permanent) {
		destroyInternal(permanent, false);
	}

	private static void destroyInternal(boolean permanent, boolean skipGlFinish) {
		if (permanent) {
			permanentFallback = true;
		}
		owningCurrentFrame = false;
		Win32DxgiFlipCore c = core;
		core = null;
		boolean workerExited = true;
		if (c != null) {
			workerExited = c.destroy();
			if (!workerExited) {
				// Worker hung and leaked its D3D11 shared textures; disable future generations
				// regardless of whether a GL context is currently bound.
				permanentFallback = true;
			}
		}
		boolean hadGlResources = c != null || glSharedTex != null || glMemObjs != null || glSrcFbo != 0;
		boolean hasGl = false;
		if (hadGlResources) {
			try {
				hasGl = GL.getCapabilities() != null;
			} catch (Throwable ignored) {
			}
		}
		if (hasGl) {
			boolean glIdle = false;
			if (!skipGlFinish) {
				try {
					GL11.glFinish();
					glIdle = true;
				} catch (Throwable ignored) {
				}
			}
			// Never destroy GL shared imports while the D3D11 worker or an un-drained GL queue may still use them.
			if (workerExited && glIdle) {
				releaseGlImports();
			} else {
				invalidateSourceBinding();
			}
			if (glSrcFbo != 0) {
				GL30.glDeleteFramebuffers(glSrcFbo);
				glSrcFbo = 0;
			}
		}
		glMemObjs = null;
		glSharedTex = null;
		glSharedFbo = null;
		slotLastSeq = null;
		slotGlSync = null;
		slotPriorSubmitIdx = null;
		completedPriorSubmitIdx = 0L;
		ownerWindow = 0L;
		invalidateSourceBinding();
	}

	private static void drainGlErrors() {
		for (int i = 0; i < 16; i++) {
			if (GL11.glGetError() == GL11.GL_NO_ERROR) {
				break;
			}
		}
	}

	private static void checkGl(String where) {
		int err = GL11.glGetError();
		if (err != GL11.GL_NO_ERROR) {
			throw new IllegalStateException("GL error 0x" + Integer.toHexString(err) + " at " + where);
		}
	}
}
