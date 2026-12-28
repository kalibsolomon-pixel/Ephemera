package com.ephemera.render.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.render.SubmitDepth;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.core.pacing.VulkanTrialGuard;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.CaptureOptimizationService;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import java.nio.LongBuffer;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.Platform;
import org.lwjgl.vulkan.KHRExternalMemoryWin32;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkExternalImageFormatProperties;
import org.lwjgl.vulkan.VkExternalMemoryImageCreateInfo;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageFormatProperties2;
import org.lwjgl.vulkan.VkImportMemoryWin32HandleInfoKHR;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryDedicatedAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkMemoryWin32HandlePropertiesKHR;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceExternalImageFormatInfo;
import org.lwjgl.vulkan.VkPhysicalDeviceIDProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceImageFormatInfo2;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Windows asynchronous Vulkan-to-DXGI Flip-Model presenter built on {@link Win32DxgiFlipCore}.
 *
 * <p>Bypasses Windows Vulkan WSI {@code vkAcquireNextImageKHR}/{@code vkQueuePresentKHR} latency
 * and tail jitter on uncapped frames by blitting into a resolution-scaled ring (8 slots up to
 * 1440p, 4 slots at 4K+) of shared {@code ID3D11Texture2D} surfaces imported into Vulkan via
 * {@code VK_KHR_external_memory_win32} ({@code VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D11_TEXTURE_BIT})
 * with dedicated allocations.
 *
 * <p>Uses timeline-retired handoff: Vulkan releases each blitted image to
 * {@code VK_QUEUE_FAMILY_EXTERNAL} in {@code VK_IMAGE_LAYOUT_GENERAL} and signals the encoder's
 * existing timeline semaphore on Lane 0 ({@code Ephemera-VkPresent}). {@code Ephemera-DxgiPresent}
 * waits directly on that Vulkan timeline semaphore ({@code vkGetSemaphoreCounterValue} short spin
 * + finite {@code vkWaitSemaphores}), then copies and presents 1:1 via DXGI Flip-Discard
 * Allow-Tearing — zero render-thread acquire/present waits and zero extra kernel semaphores.
 */
public final class VulkanDxgiAsyncPresenter {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/VkDxgi");
	private static final String PROP = VulkanModernCapabilities.DXGI_MODE;
	private static final boolean AUTO = com.ephemera.core.pacing.DxgiOwnershipPolicy.vulkanAutomatic(PROP);
	private static final VulkanTrialGuard TRIAL = new VulkanTrialGuard();
	private static final boolean ENABLED = Platform.get() == Platform.WINDOWS
		&& (AUTO || com.ephemera.core.pacing.DxgiOwnershipPolicy.isRequested(PROP));
	private static final Integer MAX_QUEUED_OVERRIDE = Integer.getInteger("ephemera.vulkan.dxgiMaxQueued");
	private static final boolean NV_PREIN_RETIRE_REQUESTED = Platform.get() == Platform.WINDOWS
		&& Boolean.getBoolean("ephemera.vulkan.nvDxgiPreInRetire");
	private static final boolean DXGI_ASYNC_SUBMIT = Boolean.getBoolean("ephemera.vulkan.dxgiAsyncSubmit");
	private static final long MAX_PREIN_RETIRE_PIXELS = 3_686_400L;
	private static final boolean WORKER_TIMELINE =
		!"false".equalsIgnoreCase(System.getProperty("ephemera.vulkan.dxgiWorkerTimeline", "true"));
	private static final int DEFAULT_MAX_FRAME_LATENCY = 2;
	private static final int VK_SIGNAL_INTERVAL_PROP = Integer.getInteger("ephemera.vulkan.dxgiSignalInterval", 0);
	private static final String VK_SIGNAL_BEFORE_PRESENT_PROP = System.getProperty("ephemera.vulkan.dxgiSignalBeforePresent");
	private static final long PRIOR_D3D_FENCE_RECOVERY_WAIT_NS = 50_000_000L;
	private static final long SUBMIT_PENDING_DEADLINE_NS = 5_000_000_000L;
	private static final long PRE_INPUT_SLOT_WAIT_MAX_NS = Math.max(2L, Math.min(250L,
		Long.getLong("ephemera.vulkan.dxgiPreInputMaxMs", 25L))) * 1_000_000L;
	// Opt-in Vulkan DXGI catch-up smoothing experiment (default OFF until free-spin gating is validated across 720p+1440p).
	private static final long CATCHUP_SMOOTH_NS = Math.max(0L, Math.min(600L,
		Long.getLong("ephemera.vulkan.dxgiCatchupSmoothUs", 0L))) * 1_000L;
	private static final int CATCHUP_SMOOTH_RATIO_16 = Math.max(8, Math.min(15,
		Integer.getInteger("ephemera.vulkan.dxgiCatchupRatio16", 15)));
	private static final boolean B1_EXPERIMENT_ACTIVE = CATCHUP_SMOOTH_NS > 0L;
	private static final long WORKER_VK_SPIN_NS = Math.clamp(
		Long.getLong("ephemera.vulkan.dxgiWorkerSpinUs", 150L), 0L, 150L) * 1_000L;
	private static final long WORKER_VK_WAIT_SLICE_NS = 5_000_000L;
	private static final long PROMPT_DISPLAY_DRAIN_MAX_NS = 6_000_000L;
	private static final long VK_DRAIN_DEADLINE_NS = 1_500_000_000L;
	private static final long CLOCK_JUMP_THRESHOLD_NS = 1_000_000_000L;
	private static final int MAX_CLOCK_JUMP_FORGIVENESS = 2;
	private static final long TRANSIENT_COOLDOWN_NS = 5_000_000_000L;
	private static final int MAX_TRANSIENT_DRAIN_FAILURES = 3;
	private static final int DRAIN_OK = 0;
	private static final int DRAIN_TIMEOUT = 1;
	private static final int DRAIN_FATAL = 2;
	private static final boolean DIAG = Boolean.getBoolean("ephemera.diag.vulkan");

	/** Bounded single-generation deferred cleanup when a transient timeline drain times out. */
	private record RetiredImports(VkDevice dev, long[] images, long[] memories, long[] sems, long[] vals, int syncCount) {}

	/** Package-private hook for deterministic deferred-retirement unit tests without a GPU. */
	interface RetiredOps {
		int getCounter(VkDevice dev, long sem, long[] outVal);
		void destroyImports(VkDevice dev, long[] imgs, long[] mems);
	}

	private static final RetiredOps NATIVE_RETIRED_OPS = new RetiredOps() {
		@Override
		public int getCounter(VkDevice dev, long sem, long[] outVal) {
			try (MemoryStack stack = MemoryStack.stackPush()) {
				LongBuffer pVal = stack.mallocLong(1);
				int res = VK12.vkGetSemaphoreCounterValue(dev, sem, pVal);
				outVal[0] = pVal.get(0);
				return res;
			}
		}

		@Override
		public void destroyImports(VkDevice dev, long[] imgs, long[] mems) {
			destroyImportArrays(dev, imgs, mems);
		}
	};

	private static volatile RetiredOps retiredOps = NATIVE_RETIRED_OPS;
	private static boolean permanentFallback;
	private static long cooldownUntilNs;
	private static int transientDrainFailures;
	private static boolean owningCurrentFrame;
	private static RetiredImports retiredImports;
	private static Win32DxgiFlipCore core;
	private static long ownerWindow;
	private static VulkanDevice ownerDevice;
	private static VkDevice vkDevice;
	private static int maxImportWidth;
	private static int maxImportHeight;

	private static long[] vkImages;
	private static long[] vkMemories;
	private static long[] slotLastSeq;
	private static long[] slotTimelineSems;
	private static long[] slotTimelineVals;
	private static long[] queueTimelineSems;
	private static WorkerTimelineHook workerHook;
	private static final CopyOnWriteArrayList<WorkerTimelineHook> LINGERING_VULKAN_HOOKS = new CopyOnWriteArrayList<>();
	private static final AtomicLong workerVkCompletedSeq = new AtomicLong(0L);
	private static final AtomicBoolean workerVkTimedOut = new AtomicBoolean(false);
	private static final AtomicBoolean workerVkFatalError = new AtomicBoolean(false);
	private static long renderSeq;
	private static long nextToDxgi = 1L;
	// Render-thread-only catch-up smoothing state and wait counters (inactive when default OFF).
	private static long lastPreInputExitNs;
	private static long ewmaPreInputIntervalNs;
	private static long b1DiagLastReportNs;
	private static long b1DiagFrames;
	private static long b1SmoothWaits;
	private static long b1SmoothWaitNs;
	// Render-thread-only zero-allocation spin hook for awaitSlotReady.
	private static Win32DxgiFlipCore spinCore;
	private static boolean spinOk;
	private static final Runnable SPIN_POLL_HOOK = VulkanDxgiAsyncPresenter::onAwaitSlotSpin;

	// Render-thread-only native scratch for zero-alloc vkGetSemaphoreCounterValue + vkWaitSemaphores.
	// Layout: [0..7] counterOut, [8..15] semHandle, [16..23] waitValue, [24..] VkSemaphoreWaitInfo
	private static long renderScratchAddr;
	private static long renderCounterAddr;
	private static long renderSemAddr;
	private static long renderValAddr;
	private static long renderWaitInfoAddr;

	// Optional diagnostics
	private static long diagLastReportNs;
	private static long diagFrames;
	private static long diagVkWaitNs;
	private static int activeMaxQueued = 2;
	private static boolean activeNvPreInRetire;
	// Render thread only. Consumed once by prepareFrame, never inherited by the next frame.
	private static boolean retireBeforeInput;
	private static long lastPreInputSlotWaitNs;

	private VulkanDxgiAsyncPresenter() {}

	// A lost device stays lost even after the present worker's per-generation flags reset.
	private record DeviceLoss(VkDevice device, String operation) {}
	private static volatile DeviceLoss deviceLoss;

	static int observeResult(VkDevice device, int result, String operation) {
		if (result == VK10.VK_ERROR_DEVICE_LOST) deviceLoss = new DeviceLoss(device, operation);
		return result;
	}

	public static void checkDevice(VkDevice device) {
		DeviceLoss loss = deviceLoss;
		if (loss != null && loss.device == device) {
			if (core != null && vkDevice == device) core.reportFailure("Vulkan device lost during " + loss.operation);
			throw new com.mojang.blaze3d.GpuDeviceLossException("VK_ERROR_DEVICE_LOST during Vulkan " + loss.operation);
		}
	}

	public static boolean isEnabled() {
		return ENABLED && !permanentFallback
			// Preserve sticky ownership through pause and focus changes. Once WSI owns
			// the window again, do not restart a failed NVIDIA heartbeat trial.
			&& (owningCurrentFrame || !activeNvPreInRetire || !VulkanNvDxgiHeartbeat.retiredForDevice(vkDevice))
			&& VulkanModernCapabilities.externalMemoryWin32Enabled()
			&& VulkanModernCapabilities.modernSyncActive();
	}

	static boolean canTakeOverReflex() {
		return NV_PREIN_RETIRE_REQUESTED && VulkanNvDxgiHeartbeat.isRequested() && WORKER_TIMELINE
			&& !DXGI_ASYNC_SUBMIT && Win32DxgiFlipCore.preInputWaitEnabled()
			&& VulkanModernCapabilities.swapchainMaintenance1Enabled() && isEnabled()
			&& SubmitDepth.ALLOWED && EphemeraCommon.config().backendVulkanThroughputQueue
			&& VulkanLowLatencyRuntime.hasEncoder() && !CaptureOptimizationService.isCaptureActive()
			&& (cooldownUntilNs == 0L || System.nanoTime() >= cooldownUntilNs);
	}

	public static boolean isActive() {
		Win32DxgiFlipCore c = core;
		return c != null && !permanentFallback && !c.hasFailed();
	}

	/** True while a prior generation's imported Vulkan surfaces await timeline completion for deferred cleanup. */
	public static boolean hasRetiredImports() {
		return retiredImports != null || VulkanNvDxgiHeartbeat.hasRetiredGenerations();
	}

	/** True only while DXGI actively owns the current frame (false during native WSI fallback/capped/unfocused frames). */
	public static boolean ownsCurrentFrame() {
		return isActive() && owningCurrentFrame;
	}

	/** True when sustained frame pacing is below the high-FPS DXGI band (signals REFLEX to engage). */
	public static boolean isLowFpsMode() {
		Win32DxgiFlipCore c = core;
		return c != null && c.isLowFpsMode();
	}

	/** Read-only sequence snapshots for outlier stall attribution (render thread). */
	static long renderSeq() { return renderSeq; }
	static long enqueuedSeq() { Win32DxgiFlipCore c = core; return c != null ? c.enqueuedSeq() : -1L; }
	static long presentedSeq() { Win32DxgiFlipCore c = core; return c != null ? c.presentedSeq() : -1L; }
	static long cachedCompletedD3dFence() { Win32DxgiFlipCore c = core; return c != null ? c.cachedCompletedFence() : -1L; }

	private static void setOwningCurrentFrame(boolean owned) {
		if (!owned) retireBeforeInput = false;
		if (owningCurrentFrame != owned) {
			owningCurrentFrame = owned;
			VulkanLowLatencyRuntime.onPresentationPathChanged();
		}
	}

	/**
	 * Render thread: non-fatal pre-input slot wait executed BEFORE {@code pollEvents()}, game-clock
	 * advance, and mouse consumption so copy-queue backpressure never makes aim or animation
	 * timestamps stale. Never mutates {@code lastPrepareNs} or disables DXGI on failure.
	 */
	static int resolveMaxQueued(int vendorId, boolean discrete, int ringSize, int width, int height,
								Integer maxQueuedOverride, boolean nvPreInRetireRequested,
								boolean workerTimeline, boolean asyncSubmit) {
		int def = (vendorId == VulkanModernCapabilities.VENDOR_NVIDIA && discrete
			&& nvPreInRetireRequested && workerTimeline && !asyncSubmit
			&& ringSize >= 8 && (long) width * height <= MAX_PREIN_RETIRE_PIXELS) ? 3 : 2;
		int raw = maxQueuedOverride != null ? maxQueuedOverride : def;
		return Math.max(2, Math.min(ringSize - 1, raw));
	}

	static int resolveMaxFrameLatency(int vendorId, boolean discrete, int ringSize, int width, int height,
									  boolean nvPreInRetireRequested, boolean workerTimeline, boolean asyncSubmit) {
		return (vendorId == VulkanModernCapabilities.VENDOR_NVIDIA && discrete
			&& nvPreInRetireRequested && workerTimeline && !asyncSubmit
			&& ringSize >= 8 && (long) width * height <= MAX_PREIN_RETIRE_PIXELS) ? 3 : DEFAULT_MAX_FRAME_LATENCY;
	}

	public static long lastPreInputSlotWaitNs() {
		return lastPreInputSlotWaitNs;
	}

	static boolean canRetireBeforeInput(boolean uncappedGameplay, EphemeraConfig.VulkanLowLatencyMode mode,
			boolean deepQueue, boolean lowFps, boolean healthy, int width, int height) {
		return uncappedGameplay && mode == EphemeraConfig.VulkanLowLatencyMode.REFLEX && deepQueue
			&& !lowFps && healthy && width > 0 && height > 0 && (long) width * height <= MAX_PREIN_RETIRE_PIXELS;
	}

	/** A kernel wait parks the core and wakes it late. Poll through a normal frame, then fall back to the driver. */
	static long retirementPollNs(int width, int height) {
		return (long) width * height > 921_600L ? 1_200_000L : 600_000L;
	}

	public static long preInputRetirementPollNs() {
		Win32DxgiFlipCore c = core;
		return c == null ? 0L : retirementPollNs(c.width(), c.height());
	}

	public static boolean isPreInputRetirementEligible() {
		return retireBeforeInput;
	}

	static int frameQueueLimit(int configured, boolean managed, boolean retire) {
		return managed && !retire ? 2 : configured;
	}

	public static long awaitNextSlotBeforeInput(boolean uncappedGameplay) {
		retireBeforeInput = false;
		lastPreInputSlotWaitNs = 0L;
		if (!Win32DxgiFlipCore.preInputWaitEnabled()) {
			return 0L;
		}
		Win32DxgiFlipCore c = core;
		if (c == null || !owningCurrentFrame || permanentFallback || c.hasFailed()) {
			return 0L;
		}
		if (activeNvPreInRetire && VulkanLowLatencyRuntime.hasEncoder() && !VulkanNativeLowLatency.blocksDxgi()) {
			EphemeraConfig config = EphemeraCommon.config();
			boolean deep = SubmitDepth.select(config.backendVulkanThroughputQueue,
				VulkanAsyncPresenter.isDeepPipeline(), false) == SubmitDepth.DEEP;
			retireBeforeInput = canRetireBeforeInput(uncappedGameplay, config.backendVulkanLowLatency,
				deep, c.isLowFpsMode(), VulkanNvDxgiHeartbeat.isHealthyForCurrentDevice(vkDevice), c.width(), c.height());
		}
		long nextSeq = renderSeq + 1L;
		int slot = (int) ((nextSeq - 1L) & c.ringMask());
		long prevSeq = slotLastSeq[slot];
		int maxQueued = frameQueueLimit(activeMaxQueued, activeNvPreInRetire, retireBeforeInput);
		boolean slotReady = c.isSlotImmediatelyReady(nextSeq, prevSeq, maxQueued);
		// Zero-JNI fast exit on CPU-bound frames where the next slot is already free and retired.
		if (slotReady && !B1_EXPERIMENT_ACTIVE) {
			return 0L;
		}
		if (!WORKER_TIMELINE && !slotReady && !pollReadyFramesInternal(c)) {
			return 0L;
		}
		long queueWaitedNs = 0L;
		int reason = 0;
		if (!slotReady && !c.isSlotImmediatelyReady(nextSeq, prevSeq, maxQueued)) {
			if (FrameStallDiagnostics.isEnabled()) {
				long pres = c.presentedSeq();
				int effMaxQ = c.isLowFpsMode() ? Math.min(2, maxQueued) : maxQueued;
				if ((nextSeq - pres) > effMaxQ) {
					reason |= FrameStallDiagnostics.PREIN_QUEUE_LIMIT;
				}
				long neededFence = c.coveringFenceFor(prevSeq);
				long vkDone = WORKER_TIMELINE ? workerVkCompletedSeq.get() : (nextToDxgi - 1L);
				if (neededFence > 0L && vkDone < neededFence) {
					reason |= FrameStallDiagnostics.PREIN_VK_TIMELINE;
				}
				if (neededFence > 0L && (pres < neededFence || c.cachedCompletedFence() < neededFence)) {
					reason |= FrameStallDiagnostics.PREIN_D3D_FENCE;
				}
			}
			if (WORKER_TIMELINE) {
				queueWaitedNs = c.awaitSlotBeforeInput(nextSeq, prevSeq, maxQueued, null, PRE_INPUT_SLOT_WAIT_MAX_NS);
			} else {
				spinCore = c;
				spinOk = true;
				queueWaitedNs = c.awaitSlotBeforeInput(nextSeq, prevSeq, maxQueued, SPIN_POLL_HOOK, PRE_INPUT_SLOT_WAIT_MAX_NS);
				spinCore = null;
			}
			if (queueWaitedNs > 0L && FrameStallDiagnostics.isEnabled()) {
				FrameStallDiagnostics.recordPreInputWait(queueWaitedNs, reason);
				int stallPhase = c.lastWaitStallPhase();
				if (stallPhase >= 0) {
					FrameStallDiagnostics.recordDxgiWorkerStall(
						Win32DxgiFlipCore.workerPhaseName(stallPhase), c.lastWaitStallNs(), c.lastWaitStallSeq(), c.pairedSignals(), c.slowPresent());
				}
			}
		}
		long b1WaitedNs = 0L;
		if (B1_EXPERIMENT_ACTIVE && !c.hasFailed()) {
			b1DiagFrames++;
			long sw = smoothCatchupBeforeInput();
			if (sw > 0L) {
				b1SmoothWaits++;
				b1SmoothWaitNs += sw;
				b1WaitedNs = sw;
				if (FrameStallDiagnostics.isEnabled()) {
					FrameStallDiagnostics.recordPreInputWait(sw, 0);
				}
			}
			if (DIAG) {
				long now = System.nanoTime();
				if (b1DiagLastReportNs == 0L) {
					b1DiagLastReportNs = now;
				} else if (now - b1DiagLastReportNs >= 2_000_000_000L) {
					LOGGER.info("VkDxgiB1 [catchupUs={}, ratio={}/16]: frames={} smoothWaits={}(avg={}us)",
						CATCHUP_SMOOTH_NS / 1_000L, CATCHUP_SMOOTH_RATIO_16, b1DiagFrames,
						b1SmoothWaits, b1SmoothWaits > 0L ? (b1SmoothWaitNs / b1SmoothWaits / 1_000L) : 0L);
					b1DiagLastReportNs = now;
					b1DiagFrames = 0L;
					b1SmoothWaits = 0L;
					b1SmoothWaitNs = 0L;
				}
			}
		}
		lastPreInputSlotWaitNs = queueWaitedNs;
		return queueWaitedNs + b1WaitedNs;
	}

	/** Opt-in B1 experiment: damp short catch-up frames before pollEvents() to break 0.70ms/0.14ms alternation. */
	private static long smoothCatchupBeforeInput() {
		long now = System.nanoTime();
		long prev = lastPreInputExitNs;
		if (prev == 0L) {
			lastPreInputExitNs = now;
			return 0L;
		}
		long interval = now - prev;
		if (interval <= 0L || interval > 10_000_000L) {
			lastPreInputExitNs = now;
			ewmaPreInputIntervalNs = 0L;
			return 0L;
		}
		long ewma = ewmaPreInputIntervalNs;
		long targetSpacing = ewma == 0L ? 0L : Math.min(CATCHUP_SMOOTH_NS, (ewma * CATCHUP_SMOOTH_RATIO_16) >>> 4);
		long waitedNs = 0L;
		if (targetSpacing > 0L && interval < targetSpacing) {
			long targetTime = prev + targetSpacing;
			long startWait = now;
			while ((now = System.nanoTime()) < targetTime) {
				Thread.onSpinWait();
			}
			waitedNs = Math.max(0L, now - startWait);
		}
		long pacedInterval = now - prev;
		if (ewma == 0L) {
			ewma = pacedInterval;
		} else {
			ewma += (pacedInterval - ewma) >> 4;
		}
		ewmaPreInputIntervalNs = ewma;
		lastPreInputExitNs = now;
		return waitedNs;
	}

	/** Marks the current frame as native WSI and disarms any pending DXGI child-window show. */
	public static void noteNativeFrame() {
		setOwningCurrentFrame(false);
		VulkanNvDxgiHeartbeat.noteNativePresent();
		lastPreInputExitNs = 0L;
		ewmaPreInputIntervalNs = 0L;
		Win32DxgiFlipCore c = core;
		if (c != null) {
			c.disarmDeferredShow();
		}
	}

	/** True when the child HWND is visible or queued DXGI frames still need draining before WSI owns the window. */
	public static boolean needsDrainForNative() {
		Win32DxgiFlipCore c = core;
		return c != null && (c.isChildVisible() || (!WORKER_TIMELINE && nextToDxgi <= renderSeq) || c.presentedSeq() < renderSeq);
	}

	/** Permanently disables DXGI presentation for this session after an unrecoverable invariant failure. */
	public static void failAndDisable(String reason) {
		LOGGER.warn("Vulkan->DXGI presenter disabling ({}); falling back to native WSI", reason);
		destroyInternal(true, true);
	}

	/**
	 * Temporarily pauses DXGI presentation (e.g. during sustained mod-resized targets like video
	 * export) without counting against drain failure strikes or permanently disabling DXGI.
	 */
	public static void enterTransientCooldown(String reason) {
		LOGGER.info("Vulkan->DXGI pausing for {} ms ({}); using native WSI until sizes match",
			TRANSIENT_COOLDOWN_NS / 1_000_000L, reason);
		cooldownUntilNs = System.nanoTime() + TRANSIENT_COOLDOWN_NS;
		hideAndDrain();
	}

	public static boolean isChildVisible() {
		Win32DxgiFlipCore c = core;
		return c != null && c.isChildVisible();
	}

	public static long vkImage(int slot) {
		long[] imgs = vkImages;
		return imgs != null && slot >= 0 && slot < imgs.length ? imgs[slot] : 0L;
	}

	/** Render thread: non-blocking poll promoting GPU-completed Vulkan frames to {@code Ephemera-DxgiPresent}. */
	public static void pollReadyFrames() {
		VulkanNvDxgiHeartbeat.tryReapRetired();
		if (retiredImports != null) {
			tryReapRetiredImports(null);
		}
		Win32DxgiFlipCore c = core;
		if (c == null || permanentFallback || c.hasFailed()) {
			return;
		}
		if (!WORKER_TIMELINE && !pollReadyFramesInternal(c)) {
			LOGGER.warn("Vulkan timeline poll failed; falling back to native WSI");
			destroyInternal(true, true);
			return;
		}
		c.syncChildVisibility();
	}

	static int chooseSignalInterval(int ringSize) {
		if (VK_SIGNAL_INTERVAL_PROP == 1 || VK_SIGNAL_INTERVAL_PROP == 2
			|| VK_SIGNAL_INTERVAL_PROP == 4 || VK_SIGNAL_INTERVAL_PROP == 8) {
			return Math.min(VK_SIGNAL_INTERVAL_PROP, Math.max(1, ringSize >> 1));
		}
		// Keep default per-frame pre-Present signaling across all ring sizes to protect 1%/0.1% lows
		// (opt-in batching remains available via -Dephemera.vulkan.dxgiSignalInterval / dxgiSignalBeforePresent).
		return 1;
	}

	static boolean chooseSignalBeforePresent(int ringSize) {
		if (VK_SIGNAL_BEFORE_PRESENT_PROP != null) {
			return "true".equalsIgnoreCase(VK_SIGNAL_BEFORE_PRESENT_PROP);
		}
		return true;
	}

	/**
	 * Render thread: acquires the next shared DXGI slot for Vulkan blitting, waiting only if the
	 * DXGI ring is full or D3D11 has not yet retired the slot's previous copy.
	 * Returns slot index {@code >= 0}, or {@code -1} to fall back to native Vulkan WSI.
	 */
	public static int prepareFrame(long windowHandle, VulkanDevice device, int width, int height) {
		VulkanNvDxgiHeartbeat.tryReapRetired();
		// Always reap any retired Vulkan imports even after permanentFallback so VRAM and child
		// handles are freed as soon as the GPU finishes (required before vkDestroyDevice).
		if (retiredImports != null && !tryReapRetiredImports(device != null ? device.vkDevice() : null)) {
			noteNativeFrame();
			return -1;
		}
		if (VulkanAsyncPresenter.isSubmitFailed()) {
			if (!permanentFallback || core != null) {
				failAndDisable("async Vulkan submit failed");
			}
			return -1;
		}
		if (!isEnabled() || windowHandle == 0L || device == null || width <= 0 || height <= 0
			|| CaptureOptimizationService.isCaptureActive()) {
			noteNativeFrame();
			return -1;
		}
		if (cooldownUntilNs != 0L) {
			if (System.nanoTime() < cooldownUntilNs) {
				noteNativeFrame();
				return -1;
			}
			cooldownUntilNs = 0L;
		}
		Win32DxgiFlipCore c = core;
		if (c != null && c.hasFailed()) {
			if (WORKER_TIMELINE && (workerVkTimedOut.get() || workerVkCompletedSeq.get() < renderSeq)) {
				VulkanAsyncPresenter.markGpuDrainTimedOut();
			}
			LOGGER.warn("Ephemera-DxgiPresent (Vulkan) failed ({}); falling back to native WSI", c.failureReason());
			destroyInternal(true, true);
			return -1;
		}
		if (c == null || ownerWindow != windowHandle || ownerDevice != device
			|| c.ringSize() != Win32DxgiFlipCore.chooseRingSize(width, height)) {
			if (!initForWindow(windowHandle, device, width, height)) {
				return -1;
			}
			c = core;
		} else if (c.width() != width || c.height() != height) {
			if (!resize(device, width, height)) {
				return -1;
			}
			c = core;
		} else if (!owningCurrentFrame) {
			VulkanNvDxgiHeartbeat.onSafeBoundary(device);
		}

		c.syncChildVisibility();
		long nextSeq = renderSeq + 1L;
		int slot = (int) ((nextSeq - 1L) & c.ringMask());
		long prevSeq = slotLastSeq[slot];
		int maxQueued = frameQueueLimit(activeMaxQueued, activeNvPreInRetire, retireBeforeInput);
		retireBeforeInput = false;

		long t0 = DIAG ? System.nanoTime() : 0L;
		boolean ready;
		if (WORKER_TIMELINE) {
			ready = c.awaitSlotReady(nextSeq, prevSeq, maxQueued, null);
			if (FrameStallDiagnostics.isEnabled() && c.lastWaitStallPhase() >= 0) {
				FrameStallDiagnostics.recordDxgiWorkerStall(
					Win32DxgiFlipCore.workerPhaseName(c.lastWaitStallPhase()), c.lastWaitStallNs(), c.lastWaitStallSeq(), c.pairedSignals(), c.slowPresent());
			}
			if (!ready) {
				if (workerVkTimedOut.get() || workerVkCompletedSeq.get() < renderSeq) {
					VulkanAsyncPresenter.markGpuDrainTimedOut();
				}
				LOGGER.warn("Vulkan->DXGI backpressure failed ({}); falling back to native WSI", c.failureReason());
				destroyInternal(true, true);
				return -1;
			}
		} else {
			if (!pollReadyFramesInternal(c)) {
				LOGGER.warn("Vulkan timeline poll failed; falling back to native WSI");
				destroyInternal(true, true);
				return -1;
			}
			long neededFence = c.coveringFenceFor(prevSeq);
			if (neededFence > 0L && nextToDxgi <= neededFence) {
				VulkanAsyncPresenter.awaitIdle();
				int drainStatus = drainVulkanThrough(c, neededFence);
				if (drainStatus != DRAIN_OK) {
					if (drainStatus == DRAIN_TIMEOUT) {
						VulkanAsyncPresenter.markGpuDrainTimedOut();
					}
					LOGGER.warn("Vulkan timeline drain failed (status={}); falling back to native WSI", drainStatus);
					destroyInternal(true, true);
					return -1;
				}
			}
			spinCore = c;
			spinOk = true;
			ready = c.awaitSlotReady(nextSeq, prevSeq, maxQueued, SPIN_POLL_HOOK);
			spinCore = null;
			if (FrameStallDiagnostics.isEnabled() && c.lastWaitStallPhase() >= 0) {
				FrameStallDiagnostics.recordDxgiWorkerStall(
					Win32DxgiFlipCore.workerPhaseName(c.lastWaitStallPhase()), c.lastWaitStallNs(), c.lastWaitStallSeq(), c.pairedSignals(), c.slowPresent());
			}
			if (!ready || !spinOk) {
				if (nextToDxgi <= renderSeq) {
					VulkanAsyncPresenter.markGpuDrainTimedOut();
				}
				LOGGER.warn("Vulkan->DXGI backpressure failed ({}); falling back to native WSI", c.failureReason());
				destroyInternal(true, true);
				return -1;
			}
		}
		if (DIAG) {
			diagVkWaitNs += System.nanoTime() - t0;
		}
		if (activeNvPreInRetire) c.updateVulkanFrameLatency(maxQueued);
		setOwningCurrentFrame(true);
		return slot;
	}

	/**
	 * Render thread: enqueues the blitted shared Vulkan slot to {@code Ephemera-DxgiPresent}.
	 * Called after {@code VulkanCommandEncoder.submit()} has submitted (or queued on Lane 0) the
	 * command buffer that signals {@code timelineSem} to {@code timelineVal}.
	 */
	public static void commitFrame(int slot, long timelineSem, long timelineVal) {
		commitFrame(slot, timelineSem, timelineVal, false);
	}

	/**
	 * Render thread: enqueues the blitted shared Vulkan slot to {@code Ephemera-DxgiPresent}.
	 * When {@code promptDisplay} is {@code true} (sticky DXGI during transient menu, loading,
	 * disconnect, pause, or unfocused frames), performs a brief bounded non-fatal drain so the
	 * rendered frame is promoted and presented immediately without waiting for another render tick.
	 */
	public static void commitFrame(int slot, long timelineSem, long timelineVal, boolean promptDisplay) {
		Win32DxgiFlipCore c = core;
		if (c == null || permanentFallback || slot < 0 || slot >= c.ringSize()) {
			setOwningCurrentFrame(false);
			return;
		}
		if (timelineSem == 0L || timelineVal <= 0L) {
			LOGGER.warn("Vulkan->DXGI commit missing timeline sync (sem={}, val={}); falling back to native WSI",
				timelineSem, timelineVal);
			destroyInternal(true, true);
			return;
		}
		long seq = ++renderSeq;
		slotLastSeq[slot] = seq;
		slotTimelineSems[slot] = timelineSem;
		slotTimelineVals[slot] = timelineVal;
		if (c.hasFailed()) {
			// Record this just-submitted blit's timeline sync BEFORE tearing down so
			// captureRetiredImports never frees vkImages[slot] while the GPU blit is still in flight.
			if (WORKER_TIMELINE && (workerVkTimedOut.get() || workerVkCompletedSeq.get() < renderSeq)) {
				VulkanAsyncPresenter.markGpuDrainTimedOut();
			}
			LOGGER.warn("Ephemera-DxgiPresent (Vulkan) failed before commit ({}); deferring import retirement and falling back to native WSI",
				c.failureReason());
			destroyInternal(true, true);
			return;
		}
		c.armShowAfter(seq);
		if (WORKER_TIMELINE) {
			// Publish immediately to Ephemera-DxgiPresent: worker waits on the Vulkan timeline
			// semaphore directly so D3D11 CopyResource+Present overlaps frame N+1 CPU work.
			queueTimelineSems[(int) ((seq - 1L) & c.ringMask())] = timelineSem;
			c.enqueue(slot, seq, timelineVal);
			if (promptDisplay) {
				c.drainPresentedBriefly(seq, PROMPT_DISPLAY_DRAIN_MAX_NS);
			}
		} else {
			if (!pollReadyFramesInternal(c)) {
				LOGGER.warn("Vulkan timeline poll failed on commit; falling back to native WSI");
				destroyInternal(true, true);
				return;
			}
			if (promptDisplay) {
				drainPromptDisplayBriefly(c, seq);
			}
		}
		c.syncChildVisibility();
		if (VulkanNvDxgiHeartbeat.isRequested()) {
			VulkanNvDxgiHeartbeat.maybeBeat(ownerDevice,
				!VulkanAsyncPresenter.isSubmitFailed() && VulkanAsyncPresenter.isIdle());
		}

		if (DIAG) {
			diagFrames++;
			long now = System.nanoTime();
			if (diagLastReportNs == 0L) {
				diagLastReportNs = now;
			} else if (now - diagLastReportNs >= 2_000_000_000L) {
				long elapsed = now - diagLastReportNs;
				long f = diagFrames;
				long[] dx = c.consumeDiagTotals();
				long df = dx[0];
				LOGGER.info("VkDxgiDiag: fps={} vkWait={}us dxTot={}us [vkSem={}us copy={}us pres={}us] (rendered={} presented={} fence={}) busyFrames={}/{} retries={} {} busyUs={} gap4={}",
					String.format("%.1f", f * 1e9 / elapsed),
					f > 0 ? diagVkWaitNs / f / 1000L : 0L,
					df > 0 ? dx[1] / df / 1000L : 0L,
					df > 0 ? dx[2] / df / 1000L : 0L,
					df > 0 ? dx[3] / df / 1000L : 0L,
					df > 0 ? dx[4] / df / 1000L : 0L,
					renderSeq, c.presentedSeq(), c.completedD3dFence(), dx[5], df, dx[6],
					workerHook == null ? "" : workerHook.sampleWaits(), dx[7] / 1000L, dx[8]);
				diagLastReportNs = now;
				diagFrames = 0L;
				diagVkWaitNs = 0L;
			}
		}
	}

	/**
	 * Brief non-fatal drain for sticky DXGI transient frames: promotes the just-submitted Vulkan
	 * frame and waits briefly for {@code Ephemera-DxgiPresent} to present it so disconnect/loading
	 * screens never stall behind an unpolled timeline. Timeout is harmless.
	 */
	private static void drainPromptDisplayBriefly(Win32DxgiFlipCore c, long targetSeq) {
		if (c == null || c.hasFailed() || targetSeq <= 0L) {
			return;
		}
		long deadline = System.nanoTime() + PROMPT_DISPLAY_DRAIN_MAX_NS;
		int spins = 0;
		while (nextToDxgi <= targetSeq && System.nanoTime() < deadline) {
			if (!pollReadyFramesInternal(c)) {
				return;
			}
			if (nextToDxgi > targetSeq) {
				break;
			}
			if ((++spins & 15) == 0) {
				Win32DisplayRuntime.parkNanos(150_000L);
			} else {
				Thread.onSpinWait();
			}
		}
		long rem = deadline - System.nanoTime();
		if (nextToDxgi > targetSeq && rem > 0L) {
			c.drainPresentedBriefly(targetSeq, rem);
		}
	}

	/** Hides the DXGI child window immediately, then drains queued Vulkan submits and DXGI presents for native WSI. */
	public static void hideAndDrain() {
		setOwningCurrentFrame(false);
		Win32DxgiFlipCore c = core;
		if (c == null) {
			return;
		}
		// Hide the child HWND FIRST on its owning render thread so DWM immediately releases
		// Independent Flip ownership before any native WSI acquire/present or queue drain runs.
		c.disarmDeferredShow();
		c.showChildNow(false);
		Throwable idleErr = null;
		int vkDrain = DRAIN_FATAL;
		boolean dxOk = false;
		try {
			// Ensure Lane 0 has issued every queued vkQueueSubmit2KHR before waiting on timeline values.
			VulkanAsyncPresenter.awaitIdle();
			if (WORKER_TIMELINE) {
				dxOk = c.quiesceAndDrain(renderSeq);
				vkDrain = (dxOk || (!workerVkTimedOut.get() && !workerVkFatalError.get() && workerVkCompletedSeq.get() >= renderSeq))
					? DRAIN_OK : (workerVkFatalError.get() ? DRAIN_FATAL : DRAIN_TIMEOUT);
			} else {
				vkDrain = drainVulkanThrough(c, renderSeq);
				dxOk = vkDrain == DRAIN_OK && c.quiesceAndDrain(renderSeq);
			}
		} catch (Throwable t) {
			idleErr = t;
		} finally {
			// Defensive re-hide in case an in-flight path tried to show during drain.
			c.showChildNow(false);
		}
		if (idleErr != null) {
			LOGGER.warn("Vulkan->DXGI drain interrupted by async error ({}); disabling DXGI presenter", idleErr.toString());
			destroyInternal(true, true);
			if (idleErr instanceof RuntimeException re) throw re;
			if (idleErr instanceof Error e) throw e;
			throw new IllegalStateException("Vulkan->DXGI drain interrupted by async error", idleErr);
		}
		if (vkDrain != DRAIN_OK || !dxOk) {
			if (vkDrain == DRAIN_TIMEOUT) {
				VulkanAsyncPresenter.markGpuDrainTimedOut();
			}
			transientDrainFailures++;
			boolean recoverableTransient = false;
			if (WORKER_TIMELINE) {
				WorkerTimelineHook hook = workerHook;
				long pres = c.presentedSeq();
				boolean d3dPriorDone = isPriorD3dPresentedDone(c, pres);
				recoverableTransient = canRecoverWorkerTimelineTimeout(
					vkDrain,
					workerVkFatalError.get(),
					workerVkTimedOut.get(),
					hook != null && hook.isWaitingInVulkan(),
					c.failedOnlyFromBeforeCopyOrQuiesceTimeout(),
					d3dPriorDone,
					retiredImports != null,
					transientDrainFailures);
			} else if (vkDrain == DRAIN_TIMEOUT && !c.hasFailed() && retiredImports == null
				&& transientDrainFailures < MAX_TRANSIENT_DRAIN_FAILURES) {
				// Drain only frames already enqueued to D3D11 (whose Vulkan timeline already completed)
				// so the D3D11 worker can exit cleanly while remaining Vulkan imports defer-retire.
				long enqueuedDone = nextToDxgi - 1L;
				recoverableTransient = enqueuedDone <= 0L || c.quiesceAndDrain(enqueuedDone);
			}
			if (recoverableTransient) {
				destroyInternal(false, true, true);
				if (!permanentFallback) {
					cooldownUntilNs = System.nanoTime() + TRANSIENT_COOLDOWN_NS;
					LOGGER.warn("Vulkan->DXGI transient drain timeout; cooling down for {} ms ({}/{}, deferred={})",
						TRANSIENT_COOLDOWN_NS / 1_000_000L, transientDrainFailures, MAX_TRANSIENT_DRAIN_FAILURES,
						retiredImports != null);
				} else {
					LOGGER.warn("Vulkan->DXGI drain timeout could not be deferred safely; disabling DXGI presenter");
				}
			} else {
				LOGGER.warn("Vulkan->DXGI drain failed (vkDrain={}, reason={}); disabling DXGI presenter (failures={})",
					vkDrain, c.failureReason(), transientDrainFailures);
				destroyInternal(true, true);
			}
		} else {
			transientDrainFailures = 0;
			VulkanAsyncPresenter.clearGpuDrainTimedOut();
		}
	}

	private static void onAwaitSlotSpin() {
		Win32DxgiFlipCore c = spinCore;
		if (c != null && nextToDxgi <= renderSeq) {
			if (!pollReadyFramesInternal(c)) {
				spinOk = false;
			}
		}
	}

	private static boolean pollReadyFramesInternal(Win32DxgiFlipCore c) {
		VkDevice dev = vkDevice;
		if (dev == null || renderScratchAddr == 0L) {
			return false;
		}
		int ringMask = c.ringMask();
		long queriedSem = 0L;
		long completedVal = 0L;
		while (nextToDxgi <= renderSeq) {
			int ks = (int) ((nextToDxgi - 1L) & ringMask);
			long sem = slotTimelineSems[ks];
			long val = slotTimelineVals[ks];
			if (sem == 0L || val <= 0L) {
				// Never publish an unsynchronized slot.
				return false;
			}
			if (sem != queriedSem) {
				int r = observeResult(dev, VK12.nvkGetSemaphoreCounterValue(dev, sem, renderCounterAddr), "timeline poll");
				if (r != VK10.VK_SUCCESS) {
					return false;
				}
				queriedSem = sem;
				completedVal = MemoryUtil.memGetLong(renderCounterAddr);
			}
			if (completedVal >= val) {
				slotTimelineSems[ks] = 0L;
				slotTimelineVals[ks] = 0L;
				c.enqueue(ks, nextToDxgi, 0L);
				nextToDxgi++;
			} else {
				break;
			}
		}
		return true;
	}

	private static int drainVulkanThrough(Win32DxgiFlipCore c, long targetSeq) {
		VkDevice dev = vkDevice;
		if (dev == null || renderScratchAddr == 0L) {
			return DRAIN_FATAL;
		}
		int ringMask = c.ringMask();
		long accountedNs = 0L;
		int clockJumps = 0;
		while (nextToDxgi <= targetSeq && nextToDxgi <= renderSeq) {
			int ks = (int) ((nextToDxgi - 1L) & ringMask);
			long sem = slotTimelineSems[ks];
			long val = slotTimelineVals[ks];
			if (sem == 0L || val <= 0L) {
				return DRAIN_FATAL;
			}
			int r0 = observeResult(dev, VK12.nvkGetSemaphoreCounterValue(dev, sem, renderCounterAddr), "drain poll");
			if (r0 != VK10.VK_SUCCESS) {
				return DRAIN_FATAL;
			}
			if (MemoryUtil.memGetLong(renderCounterAddr) < val) {
				MemoryUtil.memPutLong(renderSemAddr, sem);
				MemoryUtil.memPutLong(renderValAddr, val);
				while (true) {
					long remaining = VK_DRAIN_DEADLINE_NS - accountedNs;
					if (remaining <= 0L) {
						return DRAIN_TIMEOUT;
					}
					long slice = Math.min(remaining, 50_000_000L);
					long t0 = System.nanoTime();
					int r = observeResult(dev, VK12.nvkWaitSemaphores(dev, renderWaitInfoAddr, slice), "drain wait");
					long step = Math.max(0L, System.nanoTime() - t0);
					if (step > CLOCK_JUMP_THRESHOLD_NS && clockJumps < MAX_CLOCK_JUMP_FORGIVENESS) {
						clockJumps++;
						accountedNs += slice;
					} else {
						accountedNs += r == VK10.VK_TIMEOUT ? Math.max(slice, step) : step;
					}
					if (r == VK10.VK_SUCCESS) {
						break;
					}
					if (r != VK10.VK_TIMEOUT) {
						return DRAIN_FATAL;
					}
				}
			}
			slotTimelineSems[ks] = 0L;
			slotTimelineVals[ks] = 0L;
			c.enqueue(ks, nextToDxgi, 0L);
			nextToDxgi++;
		}
		return DRAIN_OK;
	}

	/**
	 * Shutdown interlock called before {@code VulkanCommandEncoder.destroy()} destroys the timeline
	 * semaphore and before {@code VulkanDevice.close()} calls {@code vkDestroyDevice}. Guarantees no
	 * active or lingering DXGI presenter worker is executing (or can subsequently enter) any Vulkan call.
	 */
	public static void ensureWorkerVulkanStoppedForShutdown(long waitNs) {
		if (core != null || workerHook != null) {
			destroyInternal(true, true);
		}
		if (!LINGERING_VULKAN_HOOKS.isEmpty()) {
			long deadline = System.nanoTime() + Math.max(0L, waitNs);
			for (WorkerTimelineHook hook : LINGERING_VULKAN_HOOKS) {
				long rem = Math.max(0L, deadline - System.nanoTime());
				if (hook.closeVulkanAccess(rem)) {
					LINGERING_VULKAN_HOOKS.remove(hook);
				} else {
					throw new IllegalStateException(
						"DXGI presenter worker is still executing a Vulkan semaphore call; aborting unsafe Vulkan teardown");
				}
			}
		}
		if (VulkanNvDxgiHeartbeat.isRequested()) {
			VulkanNvDxgiHeartbeat.ensureStoppedForShutdown(waitNs);
		}
	}

	/**
	 * Checks whether all prior D3D11 presented frames through {@code pres} have been signaled,
	 * flushed, and retired by the D3D11 GPU (tolerates odd frames and post-Present signals under
	 * {@code signalInterval > 1} once flushed by the worker).
	 */
	private static boolean isPriorD3dPresentedDone(Win32DxgiFlipCore c, long pres) {
		if (pres <= 0L) {
			return true;
		}
		if (c.flushedSignaledSeq() < pres) {
			return false;
		}
		long done = c.completedD3dFence();
		if (done >= pres) {
			return true;
		}
		if (done == -1L) {
			return false;
		}
		long deadline = System.nanoTime() + PRIOR_D3D_FENCE_RECOVERY_WAIT_NS;
		while (System.nanoTime() < deadline) {
			done = c.completedD3dFence();
			if (done >= pres) {
				return true;
			}
			if (done == -1L) {
				return false;
			}
			Win32DisplayRuntime.parkNanos(250_000L);
		}
		return c.completedD3dFence() >= pres;
	}

	static boolean canRecoverWorkerTimelineTimeout(
			int vkDrain, boolean vkFatalError, boolean vkTimedOut, boolean hookWaitingInVulkan,
			boolean coreFailedOnlyFromBeforeCopyOrQuiesce, boolean d3dPriorDone,
			boolean hasRetiredImports, int drainFailures) {
		return vkDrain == DRAIN_TIMEOUT
			&& !vkFatalError
			&& (vkTimedOut || hookWaitingInVulkan)
			&& coreFailedOnlyFromBeforeCopyOrQuiesce
			&& d3dPriorDone
			&& !hasRetiredImports
			&& drainFailures < MAX_TRANSIENT_DRAIN_FAILURES;
	}

	/** Full shutdown cleanup (call from {@code VulkanGpuSurface.close()}). */
	public static void destroy() {
		VkDevice closingDev = ownerDevice != null ? ownerDevice.vkDevice() : vkDevice;
		boolean skipQueueWait = VulkanAsyncPresenter.isWorkerTimedOut() || VulkanAsyncPresenter.isGpuDrainTimedOut();
		destroyInternal(false, skipQueueWait);
		VulkanNvDxgiHeartbeat.destroyForDevice(closingDev, VulkanQueueWait.TEARDOWN_WAIT_NS);
		if (retiredImports != null) {
			if (!tryReapRetiredImports(null) && !skipQueueWait && VulkanAsyncPresenter.isIdle()) {
				// Surface is shutting down cleanly before VkDevice destruction; give pending
				// retired imports a bounded timeline wait so child handles are released cleanly.
				awaitAndReapRetiredImports();
			}
		}
		if (AUTO) TRIAL.finish(!skipQueueWait && !permanentFallback && deviceLoss == null && retiredImports == null
			&& !VulkanAsyncPresenter.isWorkerTimedOut() && !VulkanAsyncPresenter.isGpuDrainTimedOut());
		// Never destroy handles still proven in flight on shutdown; drop reference safely.
		retiredImports = null;
	}

	private static boolean initForWindow(long windowHandle, VulkanDevice device, int width, int height) {
		destroyInternal(false);
		if (permanentFallback) {
			return false;
		}
		if (!Win32DxgiFlipCore.ensureLibraries()) {
			permanentFallback = true;
			return false;
		}
		try {
			long hwnd = RenderPlatform.nativeWindowHandle(windowHandle);
			if (hwnd == 0L) {
				permanentFallback = true;
				return false;
			}
			VkDevice dev = device.vkDevice();
			VkPhysicalDevice phys = dev.getPhysicalDevice();

			long vkLuid;
			int vendorId;
			boolean discrete;
			try (MemoryStack stack = MemoryStack.stackPush()) {
				// 1. Verify Vulkan physical device LUID for exact same-GPU D3D11 pairing.
				VkPhysicalDeviceIDProperties idProps = VkPhysicalDeviceIDProperties.calloc(stack).sType$Default();
				VkPhysicalDeviceProperties2 props2 = VkPhysicalDeviceProperties2.calloc(stack)
					.sType$Default()
					.pNext(idProps.address());
				VK11.vkGetPhysicalDeviceProperties2(phys, props2);
				vendorId = props2.properties().vendorID();
				discrete = props2.properties().deviceType() == VK10.VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU;
				if (!com.ephemera.core.pacing.DxgiOwnershipPolicy.vulkanAllowed(PROP, vendorId,
						discrete, props2.properties().deviceNameString())) {
					LOGGER.info("Vulkan DXGI selection declined {}. Using native WSI.", props2.properties().deviceNameString());
					permanentFallback = true;
					return false;
				}
				if (!idProps.deviceLUIDValid()) {
					LOGGER.info("Vulkan physical device has no valid LUID; using native WSI");
					permanentFallback = true;
					return false;
				}
				vkLuid = idProps.deviceLUID().getLong(0);

				// 2. Verify D3D11_TEXTURE_BIT importability & BLIT_DST support for R8G8B8A8_UNORM OPTIMAL.
				VkFormatProperties fmtProps = VkFormatProperties.calloc(stack);
				VK10.vkGetPhysicalDeviceFormatProperties(phys, VK10.VK_FORMAT_R8G8B8A8_UNORM, fmtProps);
				if ((fmtProps.optimalTilingFeatures() & VK10.VK_FORMAT_FEATURE_BLIT_DST_BIT) == 0) {
					LOGGER.info("Vulkan R8G8B8A8_UNORM OPTIMAL lacks BLIT_DST; using native WSI");
					permanentFallback = true;
					return false;
				}

				VkPhysicalDeviceExternalImageFormatInfo extFmtInfo = VkPhysicalDeviceExternalImageFormatInfo.calloc(stack)
					.sType$Default()
					.handleType(VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D11_TEXTURE_BIT);
				VkPhysicalDeviceImageFormatInfo2 imgFmtInfo = VkPhysicalDeviceImageFormatInfo2.calloc(stack)
					.sType$Default()
					.pNext(extFmtInfo.address())
					.format(VK10.VK_FORMAT_R8G8B8A8_UNORM)
					.type(VK10.VK_IMAGE_TYPE_2D)
					.tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
					.usage(VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT)
					.flags(0);
				VkExternalImageFormatProperties extImgProps = VkExternalImageFormatProperties.calloc(stack).sType$Default();
				VkImageFormatProperties2 imgFmtProps = VkImageFormatProperties2.calloc(stack)
					.sType$Default()
					.pNext(extImgProps.address());
				int res = VK11.vkGetPhysicalDeviceImageFormatProperties2(phys, imgFmtInfo, imgFmtProps);
				int extFeats = extImgProps.externalMemoryProperties().externalMemoryFeatures();
				if (res != VK10.VK_SUCCESS || (extFeats & VK11.VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT) == 0) {
					LOGGER.info("Vulkan D3D11_TEXTURE_BIT import unsupported (res={}, feats=0x{}); using native WSI",
						res, Integer.toHexString(extFeats));
					permanentFallback = true;
					return false;
				}
				maxImportWidth = imgFmtProps.imageFormatProperties().maxExtent().width();
				maxImportHeight = imgFmtProps.imageFormatProperties().maxExtent().height();
				if (width > maxImportWidth || height > maxImportHeight) {
					LOGGER.info("Vulkan DXGI surface {}x{} exceeds max external import extent {}x{}; using native WSI",
						width, height, maxImportWidth, maxImportHeight);
					permanentFallback = true;
					return false;
				}
				if (AUTO && !TRIAL.arm(net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir(),
						props2.properties().deviceID(), props2.properties().driverVersion())) {
					LOGGER.warn("Vulkan DXGI marker {} pending or unavailable. Using native WSI.",
						VulkanTrialGuard.markerName(props2.properties().deviceID(), props2.properties().driverVersion()));
					permanentFallback = true;
					return false;
				}
			}

			allocRenderScratch();
			vkDevice = dev;
			ownerDevice = device;
			ownerWindow = windowHandle;

			int ring = Win32DxgiFlipCore.chooseRingSize(width, height);
			queueTimelineSems = new long[ring];
			workerVkCompletedSeq.set(0L);
			workerVkTimedOut.set(false);
			workerVkFatalError.set(false);
			WorkerTimelineHook hook = WORKER_TIMELINE ? new WorkerTimelineHook(dev, ring - 1, queueTimelineSems) : null;
			workerHook = hook;

			int vkSigInt = chooseSignalInterval(ring);
			boolean vkSigBefore = chooseSignalBeforePresent(ring);
			int maxQ = resolveMaxQueued(vendorId, discrete, ring, width, height,
				MAX_QUEUED_OVERRIDE, NV_PREIN_RETIRE_REQUESTED, WORKER_TIMELINE, DXGI_ASYNC_SUBMIT);
			int maxLat = resolveMaxFrameLatency(vendorId, discrete, ring, width, height,
				NV_PREIN_RETIRE_REQUESTED, WORKER_TIMELINE, DXGI_ASYNC_SUBMIT);
			Win32DxgiFlipCore newCore = new Win32DxgiFlipCore(
				"Vulkan", hwnd, vkLuid, width, height, DIAG, hook,
				maxLat, vkSigInt, vkSigBefore);
			core = newCore;
			// The ring survives same-size-class resizes. Check the live pixel count at each frame.
			activeNvPreInRetire = NV_PREIN_RETIRE_REQUESTED && vendorId == VulkanModernCapabilities.VENDOR_NVIDIA
				&& discrete && WORKER_TIMELINE && !DXGI_ASYNC_SUBMIT && ring >= 8
				&& (MAX_QUEUED_OVERRIDE == null || MAX_QUEUED_OVERRIDE >= 3);
			activeMaxQueued = activeNvPreInRetire && MAX_QUEUED_OVERRIDE == null ? 3 : maxQ;
			retireBeforeInput = false;
			vkImages = new long[ring];
			vkMemories = new long[ring];
			slotLastSeq = new long[ring];
			slotTimelineSems = new long[ring];
			slotTimelineVals = new long[ring];
			renderSeq = 0L;
			nextToDxgi = 1L;

			importSharedTextures(newCore, dev, phys, width, height);
			VulkanNvDxgiHeartbeat.ensureInitialized(device, vendorId, discrete);
			if (AUTO) LOGGER.info("Vulkan DXGI auto selected a discrete Radeon RX and verified same-adapter imports");

			LOGGER.info("Enabled Windows async Vulkan->DXGI Flip-Model presenter ({}x{}, ring={}, maxQ={}, maxLat={}, sigInt={}, sigBeforePres={}, workerTimeline={}, catchupUs={}, catchupRatio={}/16, gpuPrio={}, LUID=0x{}, workerSpinUs={})",
				width, height, ring, activeMaxQueued,
				newCore.configuredMaxFrameLatency(), newCore.signalInterval(), newCore.signalBeforePresent(),
				WORKER_TIMELINE, CATCHUP_SMOOTH_NS / 1_000L, CATCHUP_SMOOTH_RATIO_16,
				newCore.gpuPriorityVerified() ? newCore.appliedGpuPriority() : "default",
				Long.toHexString(vkLuid), WORKER_TIMELINE ? WORKER_VK_SPIN_NS / 1000L : 0L);
			return true;
		} catch (Throwable t) {
			LOGGER.warn("Vulkan->DXGI async presenter init failed ({}); using native WSI", t.toString());
			destroyInternal(true);
			return false;
		}
	}

	private static void importSharedTextures(Win32DxgiFlipCore c, VkDevice dev, VkPhysicalDevice phys, int width, int height) {
		int ring = c.ringSize();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkPhysicalDeviceMemoryProperties memProps = VkPhysicalDeviceMemoryProperties.calloc(stack);
			VK10.vkGetPhysicalDeviceMemoryProperties(phys, memProps);

			VkExternalMemoryImageCreateInfo extImgCreate = VkExternalMemoryImageCreateInfo.calloc(stack)
				.sType$Default()
				.handleTypes(VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D11_TEXTURE_BIT);
			VkImageCreateInfo imgCreate = VkImageCreateInfo.calloc(stack)
				.sType$Default()
				.pNext(extImgCreate.address())
				.imageType(VK10.VK_IMAGE_TYPE_2D)
				.format(VK10.VK_FORMAT_R8G8B8A8_UNORM)
				.mipLevels(1)
				.arrayLayers(1)
				.samples(VK10.VK_SAMPLE_COUNT_1_BIT)
				.tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
				.usage(VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT)
				.sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
				.initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
			imgCreate.extent().set(width, height, 1);

			LongBuffer pImg = stack.mallocLong(1);
			LongBuffer pMem = stack.mallocLong(1);
			VkMemoryRequirements memReqs = VkMemoryRequirements.calloc(stack);
			VkMemoryWin32HandlePropertiesKHR handleProps = VkMemoryWin32HandlePropertiesKHR.calloc(stack).sType$Default();

			for (int i = 0; i < ring; i++) {
				int res = VK10.vkCreateImage(dev, imgCreate, null, pImg);
				if (res != VK10.VK_SUCCESS) throw new IllegalStateException("vkCreateImage[" + i + "] res=" + res);
				long img = pImg.get(0);
				vkImages[i] = img; // register immediately for clean teardown

				VK10.vkGetImageMemoryRequirements(dev, img, memReqs);
				long ntHandle = c.sharedHandle(i);
				res = KHRExternalMemoryWin32.vkGetMemoryWin32HandlePropertiesKHR(
					dev, VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D11_TEXTURE_BIT, ntHandle, handleProps);
				if (res != VK10.VK_SUCCESS) {
					throw new IllegalStateException("vkGetMemoryWin32HandlePropertiesKHR[" + i + "] res=" + res);
				}
				int typeMask = memReqs.memoryTypeBits() & handleProps.memoryTypeBits();
				int memType = pickMemoryType(memProps, typeMask);
				if (memType < 0) {
					throw new IllegalStateException("No compatible Vulkan memory type (img=0x"
						+ Integer.toHexString(memReqs.memoryTypeBits()) + ", handle=0x"
						+ Integer.toHexString(handleProps.memoryTypeBits()) + ")");
				}

				VkMemoryDedicatedAllocateInfo dedInfo = VkMemoryDedicatedAllocateInfo.calloc(stack)
					.sType$Default()
					.image(img);
				VkImportMemoryWin32HandleInfoKHR importInfo = VkImportMemoryWin32HandleInfoKHR.calloc(stack)
					.sType$Default()
					.pNext(dedInfo.address())
					.handleType(VK11.VK_EXTERNAL_MEMORY_HANDLE_TYPE_D3D11_TEXTURE_BIT)
					.handle(ntHandle);
				VkMemoryAllocateInfo allocInfo = VkMemoryAllocateInfo.calloc(stack)
					.sType$Default()
					.pNext(importInfo.address())
					.allocationSize(memReqs.size())
					.memoryTypeIndex(memType);

				res = VK10.vkAllocateMemory(dev, allocInfo, null, pMem);
				if (res != VK10.VK_SUCCESS) throw new IllegalStateException("vkAllocateMemory[" + i + "] res=" + res);
				long mem = pMem.get(0);
				vkMemories[i] = mem;

				res = VK10.vkBindImageMemory(dev, img, mem, 0L);
				if (res != VK10.VK_SUCCESS) throw new IllegalStateException("vkBindImageMemory[" + i + "] res=" + res);
			}
		}
	}

	private static int pickMemoryType(VkPhysicalDeviceMemoryProperties memProps, int typeMask) {
		int count = memProps.memoryTypeCount();
		int fallback = -1;
		for (int i = 0; i < count; i++) {
			if ((typeMask & (1 << i)) != 0) {
				if ((memProps.memoryTypes(i).propertyFlags() & VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
					return i;
				}
				if (fallback < 0) {
					fallback = i;
				}
			}
		}
		return fallback;
	}

	private static void releaseVulkanImports(VkDevice dev) {
		if (dev != null) {
			if (vkImages != null) {
				for (int i = 0; i < vkImages.length; i++) {
					if (vkImages[i] != 0L) {
						VK10.vkDestroyImage(dev, vkImages[i], null);
						vkImages[i] = 0L;
					}
				}
			}
			if (vkMemories != null) {
				for (int i = 0; i < vkMemories.length; i++) {
					if (vkMemories[i] != 0L) {
						VK10.vkFreeMemory(dev, vkMemories[i], null);
						vkMemories[i] = 0L;
					}
				}
			}
		}
		if (slotLastSeq != null) {
			for (int i = 0; i < slotLastSeq.length; i++) {
				slotLastSeq[i] = 0L;
				slotTimelineSems[i] = 0L;
				slotTimelineVals[i] = 0L;
			}
		}
	}

	private static boolean resize(VulkanDevice device, int width, int height) {
		Win32DxgiFlipCore c = core;
		if (c == null) {
			return false;
		}
		if (width > maxImportWidth || height > maxImportHeight) {
			LOGGER.warn("Vulkan->DXGI resize ({}x{}) exceeds max external import extent {}x{}; falling back to native WSI",
				width, height, maxImportWidth, maxImportHeight);
			destroyInternal(true);
			return false;
		}
		boolean queueIdleConfirmed = false;
		try {
			VulkanAsyncPresenter.awaitIdle();
			if (!WORKER_TIMELINE) {
				int drainStatus = drainVulkanThrough(c, renderSeq);
				if (drainStatus != DRAIN_OK) {
					if (drainStatus == DRAIN_TIMEOUT) {
						VulkanAsyncPresenter.markGpuDrainTimedOut();
					}
					throw new IllegalStateException("Timeline drain before resize failed (status=" + drainStatus + ")");
				}
			}
			if (!c.quiesceAndDrain(renderSeq)) {
				if (WORKER_TIMELINE && (workerVkTimedOut.get() || workerVkCompletedSeq.get() < renderSeq)) {
					VulkanAsyncPresenter.markGpuDrainTimedOut();
				}
				throw new IllegalStateException("Quiesce before resize failed: " + c.failureReason());
			}
			VulkanQueueWait.Result waitRes = VulkanQueueWait.waitQueueBounded(
				device.vkDevice(), device.graphicsQueue().vkQueue(), null,
				VulkanQueueWait.RESIZE_WAIT_NS, "Vulkan->DXGI resize queue idle");
			if (waitRes != VulkanQueueWait.Result.OK) {
				throw new IllegalStateException("Bounded queue idle before resize failed (" + waitRes + ")");
			}
			queueIdleConfirmed = true;
			VkDevice dev = device.vkDevice();
			releaseVulkanImports(dev);
			c.resizeAfterQuiesce(width, height);
			retireBeforeInput = false;
			importSharedTextures(c, dev, dev.getPhysicalDevice(), width, height);
			VulkanNvDxgiHeartbeat.onSafeBoundary(device);
			return true;
		} catch (Throwable t) {
			LOGGER.warn("Vulkan->DXGI resize ({}x{}) failed ({}); falling back to native WSI", width, height, t.toString());
			// If queue idle was already confirmed before import/resize threw, allow immediate release.
			destroyInternal(true, !queueIdleConfirmed);
			return false;
		}
	}

	private static boolean tryReapRetiredImports(VkDevice expectedDev) {
		RetiredImports ret = retiredImports;
		if (ret == null) {
			return true;
		}
		if (expectedDev != null && ret.dev != expectedDev) {
			return false;
		}
		RetiredOps ops = retiredOps;
		long[] counterOut = new long[1];
		try {
			for (int i = 0; i < ret.syncCount; i++) {
				int res = observeResult(ret.dev, ops.getCounter(ret.dev, ret.sems[i], counterOut), "retirement poll");
				if (res != VK10.VK_SUCCESS) {
					LOGGER.warn("Deferred Vulkan->DXGI import check failed (VkResult {}); retaining safely until exit", res);
					retiredImports = null;
					permanentFallback = true;
					return false;
				}
				if (counterOut[0] < ret.vals[i]) {
					return false;
				}
			}
		} catch (Throwable t) {
			LOGGER.warn("Deferred Vulkan->DXGI import check threw ({}); retaining safely until exit", t.toString());
			retiredImports = null;
			permanentFallback = true;
			return false;
		}
		ops.destroyImports(ret.dev, ret.images, ret.memories);
		retiredImports = null;
		VulkanAsyncPresenter.clearGpuDrainTimedOut();
		LOGGER.info("Reaped deferred Vulkan->DXGI imports after GPU catch-up");
		return true;
	}

	private static void awaitAndReapRetiredImports() {
		RetiredImports ret = retiredImports;
		if (ret == null || ret.dev == null) {
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer pSem = stack.mallocLong(1);
			LongBuffer pVal = stack.mallocLong(1);
			VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack)
				.sType$Default()
				.semaphoreCount(1)
				.pSemaphores(pSem)
				.pValues(pVal);
			long accountedNs = 0L;
			int clockJumps = 0;
			for (int i = 0; i < ret.syncCount; i++) {
				pSem.put(0, ret.sems[i]);
				pVal.put(0, ret.vals[i]);
				while (true) {
					long remaining = VK_DRAIN_DEADLINE_NS - accountedNs;
					if (remaining <= 0L) {
						return;
					}
					long slice = Math.min(remaining, 50_000_000L);
					long t0 = System.nanoTime();
					int r = observeResult(ret.dev, VK12.vkWaitSemaphores(ret.dev, waitInfo, slice), "retirement wait");
					long step = Math.max(0L, System.nanoTime() - t0);
					if (step > CLOCK_JUMP_THRESHOLD_NS && clockJumps < MAX_CLOCK_JUMP_FORGIVENESS) {
						clockJumps++;
						accountedNs += slice;
					} else {
						accountedNs += r == VK10.VK_TIMEOUT ? Math.max(slice, step) : step;
					}
					if (r == VK10.VK_SUCCESS) {
						break;
					}
					if (r != VK10.VK_TIMEOUT) {
						return;
					}
				}
			}
			destroyImportArrays(ret.dev, ret.images, ret.memories);
			retiredImports = null;
			LOGGER.info("Reaped deferred Vulkan->DXGI imports during surface shutdown");
		} catch (Throwable t) {
			LOGGER.warn("Bounded shutdown wait for deferred Vulkan->DXGI imports failed: {}", t.toString());
		}
	}

	private static void destroyImportArrays(VkDevice dev, long[] imgs, long[] mems) {
		if (dev == null) {
			return;
		}
		if (imgs != null) {
			for (int i = 0; i < imgs.length; i++) {
				if (imgs[i] != 0L) {
					VK10.vkDestroyImage(dev, imgs[i], null);
					imgs[i] = 0L;
				}
			}
		}
		if (mems != null) {
			for (int i = 0; i < mems.length; i++) {
				if (mems[i] != 0L) {
					VK10.vkFreeMemory(dev, mems[i], null);
					mems[i] = 0L;
				}
			}
		}
	}

	private static RetiredImports captureRetiredImports(VkDevice dev, int ringMask) {
		if (dev == null || vkImages == null || vkMemories == null) {
			return null;
		}
		long firstPending = WORKER_TIMELINE ? (workerVkCompletedSeq.get() + 1L) : nextToDxgi;
		long pendingCount = renderSeq - firstPending + 1L;
		if (pendingCount <= 0L) {
			return new RetiredImports(dev, vkImages, vkMemories, new long[0], new long[0], 0);
		}
		if (pendingCount > vkImages.length || slotTimelineSems == null || slotTimelineVals == null) {
			return null;
		}
		long[] sems = new long[(int) pendingCount];
		long[] vals = new long[(int) pendingCount];
		int count = 0;
		for (long s = firstPending; s <= renderSeq; s++) {
			int ks = (int) ((s - 1L) & ringMask);
			long sem = slotTimelineSems[ks];
			long val = slotTimelineVals[ks];
			if (sem == 0L || val <= 0L) {
				return null;
			}
			// Only omit a submission positively established as rejected/skipped before vkQueueSubmit2KHR;
			// preserve any in-flight or late-accepted submit so GPU-referenced imports are never freed early.
			if (VulkanAsyncPresenter.isSubmitPositivelyUnpublished(val)) {
				continue;
			}
			boolean merged = false;
			for (int i = 0; i < count; i++) {
				if (sems[i] == sem) {
					if (val > vals[i]) vals[i] = val;
					merged = true;
					break;
				}
			}
			if (!merged) {
				sems[count] = sem;
				vals[count] = val;
				count++;
			}
		}
		return new RetiredImports(dev, vkImages, vkMemories, sems, vals, count);
	}

	/** The D3D worker may still be inside Present. Check progress without releasing its imports. */
	static boolean retainedTimelinesComplete(VkDevice dev, long[] sems, long[] vals, int count, RetiredOps ops) {
		long[] counter = new long[1];
		try {
			for (int i = 0; i < count; i++) {
				int res = observeResult(dev, ops.getCounter(dev, sems[i], counter), "retained timeline poll");
				if (res != VK10.VK_SUCCESS || counter[0] < vals[i]) return false;
			}
		} catch (RuntimeException failure) {
			LOGGER.warn("Retained Vulkan timeline unavailable", failure);
			return false;
		}
		return true;
	}

	private static void destroyInternal(boolean permanent) {
		destroyInternal(permanent, false);
	}

	private static void destroyInternal(boolean permanent, boolean skipQueueWait) {
		destroyInternal(permanent, skipQueueWait, false);
	}

	private static void destroyInternal(boolean permanent, boolean skipQueueWait, boolean recoveredTimeout) {
		if (permanent) {
			permanentFallback = true;
		}
		setOwningCurrentFrame(false);
		Throwable idleErr = null;
		try {
			VulkanAsyncPresenter.awaitIdle();
		} catch (Throwable t) {
			idleErr = t;
		}
		boolean asyncIdle = VulkanAsyncPresenter.isIdle();
		boolean effectiveSkipQueueWait = skipQueueWait
			|| VulkanAsyncPresenter.isWorkerTimedOut()
			|| VulkanAsyncPresenter.isGpuDrainTimedOut();
		Win32DxgiFlipCore c = core;
		int ringMask = c != null ? c.ringMask() : 0;
		core = null;
		WorkerTimelineHook hook = workerHook;
		workerHook = null;
		// Fence off new Vulkan calls on the DXGI worker BEFORE requesting thread exit so a worker
		// waking up from a stalled D3D11 Present can never enter vkGetSemaphoreCounterValue / vkWaitSemaphores.
		if (hook != null) {
			hook.beginClose();
		}
		boolean workerExited = true;
		if (c != null) {
			workerExited = c.destroy();
			// Preserve only the timeout classified as recoverable by hideAndDrain.
			// A late D3D failure or fatal Vulkan result still ends the trial.
			if (!workerExited || (AUTO && c.hasFailed()
					&& !(recoveredTimeout && c.failedOnlyFromBeforeCopyOrQuiesceTimeout()))) {
				permanentFallback = true;
			}
		}
		if (workerExited && hook != null) {
			hook.freeScratch();
		} else if (!workerExited && hook != null && !hook.closeVulkanAccess(0L)) {
			LINGERING_VULKAN_HOOKS.add(hook);
			VulkanAsyncPresenter.markGpuDrainTimedOut();
			LOGGER.warn("DXGI presenter worker remained inside a Vulkan semaphore wait after teardown timeout; retaining shutdown interlock");
		}
		// Recheck fatal Vulkan status AFTER joining the worker (and before resetting flags below) so a
		// late VK_ERROR_DEVICE_LOST / fatal VkResult observed during teardown is never misclassified as transient.
		DeviceLoss loss = deviceLoss;
		boolean workerFatal = workerVkFatalError.get() || (loss != null && loss.device == vkDevice);
		if (workerFatal) {
			permanentFallback = true;
		}
		VulkanDevice od = ownerDevice;
		VkDevice dev = vkDevice;
		if (od != null && dev != null) {
			boolean queueIdle = false;
			// Use a bounded, result-checked fence wait on the graphics queue, and skip it whenever
			// an earlier timeline/worker/backpressure drain already timed out.
			if (workerExited && asyncIdle && !effectiveSkipQueueWait && !workerFatal) {
				try {
					VulkanQueueWait.Result waitRes = VulkanQueueWait.waitQueueBounded(
						dev, od.graphicsQueue().vkQueue(), null,
						VulkanQueueWait.RESIZE_WAIT_NS, "Vulkan->DXGI teardown queue idle");
					queueIdle = waitRes == VulkanQueueWait.Result.OK;
					if (!queueIdle) {
						LOGGER.warn("Bounded queue idle during Vulkan->DXGI teardown failed ({}); deferring/leaking imports safely", waitRes);
					}
				} catch (Throwable t) {
					LOGGER.warn("Bounded queue idle during Vulkan->DXGI teardown failed ({}); deferring/leaking imports safely", t.toString());
				}
			}
			// Never destroy Vulkan handles while a hung worker, fatal device error, or un-idled graphics queue
			// may still reference them. Separate permanent presentation disablement from deferred resource
			// retirement so non-fatal fallbacks release imported VkImage/VkDeviceMemory as soon as GPU finishes.
			if (!workerExited && asyncIdle && !workerFatal && hook != null && hook.closeVulkanAccess(0L)
					&& LINGERING_VULKAN_HOOKS.isEmpty() && !VulkanAsyncPresenter.isWorkerTimedOut() && retiredImports == null) {
				// Permanent fallback already owns this branch. A stalled D3D worker is not
				// evidence of an unfinished Vulkan submit. Never free the retained generation.
				RetiredImports pending = captureRetiredImports(dev, ringMask);
				if (pending != null && retainedTimelinesComplete(dev, pending.sems, pending.vals, pending.syncCount, retiredOps)) {
					VulkanAsyncPresenter.clearGpuDrainTimedOut();
					LOGGER.warn("Vulkan timeline completed despite DXGI worker timeout, retaining shared imports");
				}
			} else if (workerExited && asyncIdle && queueIdle && !workerFatal) {
				releaseVulkanImports(dev);
				VulkanAsyncPresenter.clearGpuDrainTimedOut();
			} else if (workerExited && asyncIdle && !workerFatal && retiredImports == null) {
				RetiredImports pending = captureRetiredImports(dev, ringMask);
				if (pending != null && pending.syncCount == 0) {
					releaseVulkanImports(dev);
					VulkanAsyncPresenter.clearGpuDrainTimedOut();
				} else if (pending != null) {
					retiredImports = pending;
					// A worker stuck in Present cannot observe newer Vulkan completions.
					// Poll the actual timeline once before falling back to the native surface.
					if (c != null && c.hasFailed()) {
						boolean drained = tryReapRetiredImports(dev);
						LOGGER.warn("Vulkan DXGI teardown: rendered={}, workerConfirmed={}, timelineDrained={}, deviceLost={}",
							renderSeq, workerVkCompletedSeq.get(), drained, deviceLoss != null && deviceLoss.device == dev);
					}
				} else {
					permanentFallback = true;
				}
			} else {
				permanentFallback = true;
			}
		}
		freeRenderScratch();
		vkImages = null;
		vkMemories = null;
		slotLastSeq = null;
		slotTimelineSems = null;
		slotTimelineVals = null;
		queueTimelineSems = null;
		workerVkCompletedSeq.set(0L);
		workerVkTimedOut.set(false);
		workerVkFatalError.set(false);
		renderSeq = 0L;
		nextToDxgi = 1L;
		lastPreInputExitNs = 0L;
		ewmaPreInputIntervalNs = 0L;
		b1DiagLastReportNs = 0L;
		b1DiagFrames = 0L;
		b1SmoothWaits = 0L;
		b1SmoothWaitNs = 0L;
		maxImportWidth = 0;
		maxImportHeight = 0;
		ownerDevice = null;
		vkDevice = null;
		ownerWindow = 0L;
		if (idleErr != null) {
			LOGGER.warn("Vulkan->DXGI teardown observed async presenter error: {}", idleErr.toString());
		}
	}

	private static void allocRenderScratch() {
		freeRenderScratch();
		int total = 24 + VkSemaphoreWaitInfo.SIZEOF;
		long base = MemoryUtil.nmemCalloc(1L, total);
		renderScratchAddr = base;
		renderCounterAddr = base;
		renderSemAddr = base + 8L;
		renderValAddr = base + 16L;
		renderWaitInfoAddr = base + 24L;
		VkSemaphoreWaitInfo info = VkSemaphoreWaitInfo.create(renderWaitInfoAddr)
			.sType$Default()
			.pNext(0L)
			.flags(0)
			.semaphoreCount(1);
		// Point pSemaphores and pValues directly into our persistent scratch block.
		MemoryUtil.memPutAddress(renderWaitInfoAddr + VkSemaphoreWaitInfo.PSEMAPHORES, renderSemAddr);
		MemoryUtil.memPutAddress(renderWaitInfoAddr + VkSemaphoreWaitInfo.PVALUES, renderValAddr);
	}

	private static void freeRenderScratch() {
		long addr = renderScratchAddr;
		if (addr != 0L) {
			renderScratchAddr = 0L;
			renderCounterAddr = 0L;
			renderSemAddr = 0L;
			renderValAddr = 0L;
			renderWaitInfoAddr = 0L;
			MemoryUtil.nmemFree(addr);
		}
	}

	/** Package-private Vulkan timeline ops for deterministic worker-interlock unit tests without a GPU. */
	interface WorkerTimelineOps {
		int getCounter(VkDevice dev, long sem, long counterAddr, long[] outVal);
		int waitSemaphore(VkDevice dev, long sem, long targetVal, long semAddr, long valAddr, long waitInfoAddr, long sliceNs);
	}

	private static final WorkerTimelineOps NATIVE_WORKER_TIMELINE_OPS = new WorkerTimelineOps() {
		@Override
		public int getCounter(VkDevice dev, long sem, long counterAddr, long[] outVal) {
			int r = VK12.nvkGetSemaphoreCounterValue(dev, sem, counterAddr);
			if (r == VK10.VK_SUCCESS) {
				outVal[0] = MemoryUtil.memGetLong(counterAddr);
			}
			return r;
		}

		@Override
		public int waitSemaphore(VkDevice dev, long sem, long targetVal, long semAddr, long valAddr, long waitInfoAddr, long sliceNs) {
			MemoryUtil.memPutLong(semAddr, sem);
			MemoryUtil.memPutLong(valAddr, targetVal);
			return VK12.nvkWaitSemaphores(dev, waitInfoAddr, sliceNs);
		}
	};

	/**
	 * Dedicated worker-thread Vulkan timeline waiter: runs on {@code Ephemera-DxgiPresent} before
	 * {@code CopyResource} so completed Vulkan frames start copying and presenting immediately
	 * without waiting for the render thread to finish the next frame and poll.
	 *
	 * <p>Uses a lock-free 4-state Vulkan-access gate ({@code IDLE <-> IN_VK}, fenced to
	 * {@code CLOSED} or {@code CLOSING_IN_VK -> CLOSED} on teardown) so a delayed worker resuming
	 * after shutdown timeout can never issue a Vulkan call against a destroyed semaphore or device.
	 */
	static final class WorkerTimelineHook implements Win32DxgiFlipCore.BeforeCopyHook {
		private static final int STATE_IDLE = 0;
		private static final int STATE_IN_VK = 1;
		private static final int STATE_CLOSED = 2;
		private static final int STATE_CLOSING_IN_VK = 3;
		private static final int VK_GUARD_STOPPED = Integer.MIN_VALUE;

		private final VkDevice dev;
		private final int ringMask;
		private final long[] sems;
		private final WorkerTimelineOps ops;
		private final long spinNs;
		private final long waitSliceNs;
		private final long drainDeadlineNs;
		private final long submitPendingDeadlineNs;
		private volatile long scratchAddr;
		private final long counterAddr;
		private final long semAddr;
		private final long valAddr;
		private final long waitInfoAddr;
		private final long[] workerCounterOut = new long[1];
		private final AtomicInteger vkState = new AtomicInteger(STATE_IDLE);
		private final Object vkCloseMonitor = new Object();
		private volatile boolean waitingInVulkan;

		// Single writer. Only the diagnostics reader tracks interval boundaries.
		private volatile long readyFrames, spinFrames, waitFrames, spinTime, waitTime, pollCount;
		private long lastReady, lastSpin, lastWait, lastSpinTime, lastWaitTime, lastPollCount;

		private String sampleWaits() {
			long ready = readyFrames, spun = spinFrames, waited = waitFrames;
			long spin = spinTime, wait = waitTime, polls = pollCount;
			String result = "timeline(ready=" + (ready - lastReady) + " spin=" + (spun - lastSpin)
				+ " wait=" + (waited - lastWait) + " polls=" + (polls - lastPollCount)
				+ " spinUs=" + (spin - lastSpinTime) / 1000 + " waitUs=" + (wait - lastWaitTime) / 1000 + ")";
			lastReady = ready;
			lastSpin = spun;
			lastWait = waited;
			lastPollCount = polls;
			lastSpinTime = spin;
			lastWaitTime = wait;
			return result;
		}

		WorkerTimelineHook(VkDevice dev, int ringMask, long[] sems) {
			this(dev, ringMask, sems, NATIVE_WORKER_TIMELINE_OPS, WORKER_VK_SPIN_NS, WORKER_VK_WAIT_SLICE_NS,
				VK_DRAIN_DEADLINE_NS, SUBMIT_PENDING_DEADLINE_NS, true);
		}

		WorkerTimelineHook(VkDevice dev, int ringMask, long[] sems, WorkerTimelineOps ops,
				long spinNs, long waitSliceNs, long drainDeadlineNs, boolean allocNativeScratch) {
			this(dev, ringMask, sems, ops, spinNs, waitSliceNs, drainDeadlineNs, SUBMIT_PENDING_DEADLINE_NS, allocNativeScratch);
		}

		WorkerTimelineHook(VkDevice dev, int ringMask, long[] sems, WorkerTimelineOps ops,
				long spinNs, long waitSliceNs, long drainDeadlineNs, long submitPendingDeadlineNs, boolean allocNativeScratch) {
			this.dev = dev;
			this.ringMask = ringMask;
			this.sems = sems;
			this.ops = ops;
			this.spinNs = spinNs;
			this.waitSliceNs = waitSliceNs;
			this.drainDeadlineNs = drainDeadlineNs;
			this.submitPendingDeadlineNs = submitPendingDeadlineNs;
			if (allocNativeScratch) {
				int total = 24 + VkSemaphoreWaitInfo.SIZEOF;
				long base = MemoryUtil.nmemCalloc(1L, total);
				if (base == 0L) {
					throw new OutOfMemoryError("Failed to allocate Vulkan DXGI worker scratch");
				}
				this.scratchAddr = base;
				this.counterAddr = base;
				this.semAddr = base + 8L;
				this.valAddr = base + 16L;
				this.waitInfoAddr = base + 24L;
				VkSemaphoreWaitInfo.create(waitInfoAddr)
					.sType$Default()
					.pNext(0L)
					.flags(0)
					.semaphoreCount(1);
				MemoryUtil.memPutAddress(waitInfoAddr + VkSemaphoreWaitInfo.PSEMAPHORES, semAddr);
				MemoryUtil.memPutAddress(waitInfoAddr + VkSemaphoreWaitInfo.PVALUES, valAddr);
			} else {
				this.scratchAddr = 0L;
				this.counterAddr = 0L;
				this.semAddr = 0L;
				this.valAddr = 0L;
				this.waitInfoAddr = 0L;
			}
		}

		boolean isWaitingInVulkan() {
			return waitingInVulkan;
		}

		/** Non-blocking fence: prevents any future Vulkan call from starting on the worker thread. */
		void beginClose() {
			while (true) {
				int s = vkState.get();
				if (s == STATE_CLOSED || s == STATE_CLOSING_IN_VK) {
					return;
				}
				if (s == STATE_IDLE) {
					if (vkState.compareAndSet(STATE_IDLE, STATE_CLOSED)) {
						return;
					}
				} else if (s == STATE_IN_VK) {
					if (vkState.compareAndSet(STATE_IN_VK, STATE_CLOSING_IN_VK)) {
						return;
					}
				}
			}
		}

		/**
		 * Permanently fences off future Vulkan calls and waits up to {@code waitNs} for any
		 * in-progress native Vulkan call on the worker thread to exit.
		 *
		 * @return {@code true} iff no Vulkan call is active and none can ever start again.
		 */
		boolean closeVulkanAccess(long waitNs) {
			beginClose();
			if (vkState.get() == STATE_CLOSED) {
				return true;
			}
			if (waitNs <= 0L) {
				return vkState.get() == STATE_CLOSED;
			}
			long deadline = System.nanoTime() + waitNs;
			synchronized (vkCloseMonitor) {
				while (vkState.get() != STATE_CLOSED) {
					long remNs = deadline - System.nanoTime();
					if (remNs <= 0L) {
						return vkState.get() == STATE_CLOSED;
					}
					long ms = remNs / 1_000_000L;
					int ns = (int) (remNs % 1_000_000L);
					try {
						vkCloseMonitor.wait(ms, ns);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						return vkState.get() == STATE_CLOSED;
					}
				}
				return true;
			}
		}

		private boolean enterVulkan(AtomicBoolean stopFlag) {
			if (stopFlag.get()) {
				return false;
			}
			if (!vkState.compareAndSet(STATE_IDLE, STATE_IN_VK)) {
				return false;
			}
			if (stopFlag.get()) {
				exitVulkan();
				return false;
			}
			return true;
		}

		private void exitVulkan() {
			if (!vkState.compareAndSet(STATE_IN_VK, STATE_IDLE)) {
				synchronized (vkCloseMonitor) {
					vkState.set(STATE_CLOSED);
					vkCloseMonitor.notifyAll();
				}
			}
		}

		private int queryCounterGuarded(long sem, AtomicBoolean stopFlag) {
			if (!enterVulkan(stopFlag)) {
				return VK_GUARD_STOPPED;
			}
			try {
				return observeResult(dev, ops.getCounter(dev, sem, counterAddr, workerCounterOut), "worker timeline poll");
			} finally {
				exitVulkan();
			}
		}

		private int waitSemaphoreGuarded(long sem, long targetVal, long sliceNs, AtomicBoolean stopFlag) {
			if (!enterVulkan(stopFlag)) {
				return VK_GUARD_STOPPED;
			}
			try {
				return observeResult(dev, ops.waitSemaphore(dev, sem, targetVal, semAddr, valAddr, waitInfoAddr, sliceNs), "worker timeline wait");
			} finally {
				exitVulkan();
			}
		}

		void freeScratch() {
			long addr = scratchAddr;
			if (addr != 0L) {
				scratchAddr = 0L;
				MemoryUtil.nmemFree(addr);
			}
		}

		@Override
		public boolean awaitReady(int slot, long seq, long targetVal, AtomicBoolean stopFlag) {
			return awaitReady(slot, seq, targetVal, stopFlag, null);
		}

		@Override
		public boolean awaitReady(int slot, long seq, long targetVal, AtomicBoolean stopFlag, Runnable flushPendingSignal) {
			if (stopFlag.get() || vkState.get() != STATE_IDLE || targetVal <= 0L || isSubmitFailedFor(targetVal)) {
				return false;
			}
			if (ops == NATIVE_WORKER_TIMELINE_OPS && (dev == null || scratchAddr == 0L)) {
				return false;
			}
			long sem = sems[(int) ((seq - 1L) & ringMask)];
			if (sem == 0L) {
				return false;
			}
			int r0 = queryCounterGuarded(sem, stopFlag);
			if (r0 == VK_GUARD_STOPPED) {
				return false;
			}
			if (r0 != VK10.VK_SUCCESS) {
				workerVkFatalError.set(true);
				return false;
			}
			if (workerCounterOut[0] >= targetVal) {
				if (DIAG) readyFrames++;
				workerVkCompletedSeq.set(seq);
				return true;
			}
			long spinStart = System.nanoTime();
			int spins = 0;
			while (spinNs > 0L) {
				if (stopFlag.get() || isSubmitFailedFor(targetVal)) {
					return false;
				}
				Thread.onSpinWait();
				Thread.onSpinWait();
				Thread.onSpinWait();
				Thread.onSpinWait();
				if ((++spins & 7) == 0) {
					int r = queryCounterGuarded(sem, stopFlag);
					if (r == VK_GUARD_STOPPED) {
						return false;
					}
					if (r != VK10.VK_SUCCESS) {
						workerVkFatalError.set(true);
						return false;
					}
					if (workerCounterOut[0] >= targetVal) {
						if (DIAG) {
							spinFrames++;
							spinTime += System.nanoTime() - spinStart;
							pollCount += spins >>> 3;
						}
						workerVkCompletedSeq.set(seq);
						return true;
					}
					if (System.nanoTime() - spinStart >= spinNs) {
						break;
					}
				}
			}
			if (DIAG) {
				spinTime += System.nanoTime() - spinStart;
				pollCount += spins >>> 3;
			}
			long accountedNs = 0L;
			long submitPendingNs = 0L;
			int clockJumps = 0;
			boolean flushedPending = false;
			waitingInVulkan = true;
			try {
				while (true) {
					if (stopFlag.get() || isSubmitFailedFor(targetVal)) {
						return false;
					}
					long remaining = drainDeadlineNs - accountedNs;
					if (remaining <= 0L) {
						workerVkTimedOut.set(true);
						return false;
					}
					long slice = Math.min(remaining, waitSliceNs);
					long t0 = System.nanoTime();
					int r = waitSemaphoreGuarded(sem, targetVal, slice, stopFlag);
					long step = Math.max(0L, System.nanoTime() - t0);
					if (DIAG) {
						waitTime += step;
						if (r == VK10.VK_SUCCESS) waitFrames++;
					}
					if (r == VK_GUARD_STOPPED) {
						return false;
					}
					long charged;
					if (step > CLOCK_JUMP_THRESHOLD_NS && clockJumps < MAX_CLOCK_JUMP_FORGIVENESS) {
						clockJumps++;
						charged = slice;
					} else {
						charged = r == VK10.VK_TIMEOUT ? Math.max(slice, step) : step;
					}
					if (r == VK10.VK_SUCCESS) {
						workerVkCompletedSeq.set(seq);
						return true;
					}
					if (r != VK10.VK_TIMEOUT) {
						workerVkFatalError.set(true);
						return false;
					}
					// After the first >5ms Vulkan wait slice, flush any unsignaled/unflushed prior
					// D3D11 frame so transient recovery under signalInterval > 1 sees true D3D11 progress.
					if (!flushedPending && flushPendingSignal != null) {
						flushedPending = true;
						flushPendingSignal.run();
					}
					// While Lane 0 is alive and still retrying vkQueueSubmit2KHR (e.g., transient OOM retry),
					// charge wait time against the separate bounded submit-pending budget instead of the 1.5s GPU deadline.
					if (VulkanAsyncPresenter.isSubmitPendingFor(targetVal) && submitPendingNs < submitPendingDeadlineNs) {
						submitPendingNs += charged;
					} else {
						accountedNs += charged;
					}
				}
			} finally {
				waitingInVulkan = false;
			}
		}

		private static boolean isSubmitFailedFor(long targetVal) {
			return VulkanAsyncPresenter.isSubmitFailed() && VulkanAsyncPresenter.lastSubmittedIndex() < targetVal;
		}
	}

	/** Tests only: registers a lingering worker hook to verify shutdown interlock enforcement. */
	static void registerLingeringHookForTest(WorkerTimelineHook hook) {
		LINGERING_VULKAN_HOOKS.add(hook);
	}

	/** Tests only: returns whether any lingering Vulkan worker hook awaits shutdown interlock completion. */
	static boolean hasLingeringVulkanHooksForTest() {
		return !LINGERING_VULKAN_HOOKS.isEmpty();
	}

	/** Tests only: exposes worker timeout and fatal-error flags after exercising {@link WorkerTimelineHook}. */
	static boolean workerVkTimedOutForTest() { return workerVkTimedOut.get(); }
	static boolean workerVkFatalErrorForTest() { return workerVkFatalError.get(); }
	static boolean isPermanentFallbackForTest() { return permanentFallback; }
	static long cooldownUntilNsForTest() { return cooldownUntilNs; }
	static int transientDrainFailuresForTest() { return transientDrainFailures; }

	/** Tests only: exercises hideAndDrain transient recovery + strike-3 escalation for worker-timeline timeouts. */
	static boolean simulateWorkerTimelineTransientRecoveryForTest(VkDevice dev, long[] imgs, long[] mems,
			long[] slotSems, long[] slotVals, long seqRendered, long seqVkCompleted,
			boolean coreFailedOnlyFromTimeout, boolean d3dPriorDone, RetiredOps ops) {
		retiredOps = ops != null ? ops : NATIVE_RETIRED_OPS;
		vkImages = imgs;
		vkMemories = mems;
		slotTimelineSems = slotSems;
		slotTimelineVals = slotVals;
		renderSeq = seqRendered;
		nextToDxgi = seqVkCompleted + 1L;
		workerVkCompletedSeq.set(seqVkCompleted);
		workerVkTimedOut.set(true);
		workerVkFatalError.set(false);
		transientDrainFailures++;
		boolean recoverable = canRecoverWorkerTimelineTimeout(
			DRAIN_TIMEOUT, workerVkFatalError.get(), workerVkTimedOut.get(), false,
			coreFailedOnlyFromTimeout, d3dPriorDone, retiredImports != null, transientDrainFailures);
		RetiredImports pending = captureRetiredImports(dev, imgs.length - 1);
		if (recoverable && pending != null) {
			if (pending.syncCount == 0) {
				retiredOps.destroyImports(dev, pending.images, pending.memories);
				VulkanAsyncPresenter.clearGpuDrainTimedOut();
			} else {
				retiredImports = pending;
			}
			cooldownUntilNs = System.nanoTime() + TRANSIENT_COOLDOWN_NS;
		} else {
			permanentFallback = true;
			if (pending != null && pending.syncCount > 0 && retiredImports == null) {
				retiredImports = pending;
			}
		}
		vkImages = null;
		vkMemories = null;
		slotTimelineSems = null;
		slotTimelineVals = null;
		renderSeq = 0L;
		nextToDxgi = 1L;
		workerVkCompletedSeq.set(0L);
		workerVkTimedOut.set(false);
		workerVkFatalError.set(false);
		return recoverable && !permanentFallback;
	}

	/** Tests only: installs synthetic retired imports + fallback state to verify reaping without a GPU. */
	static void seedRetiredForTest(VkDevice dev, long[] imgs, long[] mems, long[] sems, long[] vals,
			boolean permanent, RetiredOps ops) {
		retiredOps = ops != null ? ops : NATIVE_RETIRED_OPS;
		permanentFallback = permanent;
		retiredImports = new RetiredImports(dev, imgs, mems, sems, vals, sems.length);
	}

	/** Tests only: exercises DXGI-only teardown when every Vulkan timeline frame has already drained. */
	static void simulateDxgiOnlyFallbackAfterVulkanDrainedForTest(VkDevice dev, long[] imgs, long[] mems, RetiredOps ops) {
		retiredOps = ops != null ? ops : NATIVE_RETIRED_OPS;
		vkImages = imgs;
		vkMemories = mems;
		renderSeq = 5L;
		nextToDxgi = 6L;
		workerVkCompletedSeq.set(5L);
		RetiredImports pending = captureRetiredImports(dev, 7);
		permanentFallback = true;
		if (pending != null && pending.syncCount == 0) {
			retiredOps.destroyImports(dev, pending.images, pending.memories);
			VulkanAsyncPresenter.clearGpuDrainTimedOut();
		} else if (pending != null) {
			retiredImports = pending;
		}
		vkImages = null;
		vkMemories = null;
		renderSeq = 0L;
		nextToDxgi = 1L;
		workerVkCompletedSeq.set(0L);
	}

	/** Tests only: exercises deferred retirement capture when worker timeline completion lags renderSeq. */
	static boolean simulateWorkerTimelinePendingCaptureForTest(VkDevice dev, long[] imgs, long[] mems,
			long[] slotSems, long[] slotVals, long seqRendered, long seqVkCompleted, RetiredOps ops) {
		retiredOps = ops != null ? ops : NATIVE_RETIRED_OPS;
		vkImages = imgs;
		vkMemories = mems;
		slotTimelineSems = slotSems;
		slotTimelineVals = slotVals;
		renderSeq = seqRendered;
		nextToDxgi = seqVkCompleted + 1L;
		workerVkCompletedSeq.set(seqVkCompleted);
		RetiredImports pending = captureRetiredImports(dev, imgs.length - 1);
		permanentFallback = true;
		if (pending != null && pending.syncCount > 0) {
			retiredImports = pending;
		}
		vkImages = null;
		vkMemories = null;
		slotTimelineSems = null;
		slotTimelineVals = null;
		renderSeq = 0L;
		nextToDxgi = 1L;
		workerVkCompletedSeq.set(0L);
		return retiredImports != null;
	}

	/** Tests only: exercises a late workerVkFatalError arriving concurrently right before teardown joins the worker. */
	static boolean simulateLateFatalErrorDuringTransientTeardownForTest(VulkanDevice ownerDev, VkDevice dev,
			long[] imgs, long[] mems, long[] slotSems, long[] slotVals, long seqRendered, long seqVkCompleted,
			RetiredOps ops) {
		retiredOps = ops != null ? ops : NATIVE_RETIRED_OPS;
		vkImages = imgs;
		vkMemories = mems;
		slotTimelineSems = slotSems;
		slotTimelineVals = slotVals;
		renderSeq = seqRendered;
		nextToDxgi = seqVkCompleted + 1L;
		workerVkCompletedSeq.set(seqVkCompleted);
		workerVkTimedOut.set(true);
		workerVkFatalError.set(false);
		transientDrainFailures++;
		// Initial pre-join snapshot in hideAndDrain sees recoverable timeout (workerVkFatalError == false).
		boolean recoverableBeforeJoin = canRecoverWorkerTimelineTimeout(
			DRAIN_TIMEOUT, workerVkFatalError.get(), workerVkTimedOut.get(), true,
			true, true, retiredImports != null, transientDrainFailures);
		// Worker encounters fatal VK_ERROR_DEVICE_LOST right before exiting during destroyInternal's join.
		workerVkFatalError.set(true);
		// destroyInternal runs with permanent=false, skipQueueWait=true and rechecks workerVkFatalError after join.
		ownerDevice = ownerDev;
		vkDevice = dev;
		destroyInternal(false, true);
		if (recoverableBeforeJoin && !permanentFallback) {
			cooldownUntilNs = System.nanoTime() + TRANSIENT_COOLDOWN_NS;
		}
		return permanentFallback;
	}

	/** Tests only: restores static presenter state between test cases. */
	static void resetForTest() {
		deviceLoss = null;
		retiredOps = NATIVE_RETIRED_OPS;
		retiredImports = null;
		permanentFallback = false;
		cooldownUntilNs = 0L;
		transientDrainFailures = 0;
		owningCurrentFrame = false;
		vkImages = null;
		vkMemories = null;
		slotTimelineSems = null;
		slotTimelineVals = null;
		queueTimelineSems = null;
		workerVkCompletedSeq.set(0L);
		workerVkTimedOut.set(false);
		workerVkFatalError.set(false);
		LINGERING_VULKAN_HOOKS.clear();
		renderSeq = 0L;
		nextToDxgi = 1L;
	}
}
