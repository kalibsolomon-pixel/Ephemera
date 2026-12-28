package com.ephemera.render.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.FrameRecorder;
import com.ephemera.core.render.SwapchainAcquireQueue;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.CaptureOptimizationService;
import com.ephemera.visuals.PerformanceRecorder;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vulkan.VulkanQueue;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntConsumer;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRPresentId;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPresentIdKHR;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkSwapchainPresentModeInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asynchronous Vulkan queue submitter, swapchain presenter and pre-acquirer.
 *
 * <p>On Windows DWM / WDDM, {@code vkQueueSubmit2KHR} (~70-130 us) and {@code vkQueuePresentKHR}
 * (~250 us) block the calling CPU thread inside kernel transitions while the render thread has
 * next-frame CPU work ready. They are handed, in program order, to worker threads through
 * lock-free single-producer / single-consumer job rings:
 * <ul>
 *   <li>Lane 0 ({@code Ephemera-VkPresent}) runs {@code JOB_SUBMIT}
 *       ({@code VulkanQueue.Submission.close()}) and, unless lane 1 is active, the presents and
 *       acquires too.</li>
 *   <li>Lane 1 ({@code Ephemera-VkPresent2}) owns a second present-capable queue. It presents
 *       frame N only after lane 0 issued submit N, whose signal the present waits on, so one
 *       frame's submit overlaps the previous frame's present and acquire.</li>
 * </ul>
 *
 * <p>Acquired images queue up in a {@link SwapchainAcquireQueue}. Uncapped throughput frames keep
 * two outstanding, so a blit pops an image acquired a frame earlier instead of waiting for the
 * latest present to return.
 *
 * <p>Vulkan external synchronization is preserved because only one worker touches each
 * {@code VkQueue} and only the present lane touches {@code VkSwapchainKHR} while jobs are queued;
 * the render thread drains both lanes ({@link #awaitIdle()}) before any direct queue or swapchain
 * use. A lane's head advances only after its job has fully finished, so {@code head == tail} is
 * exactly "lane idle".
 */
public final class VulkanAsyncPresenter {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/VulkanPresent");
	private static final boolean DISABLED = Boolean.getBoolean("ephemera.vulkan.syncPresent");
	private static final boolean SYNC_SUBMIT = Boolean.getBoolean("ephemera.vulkan.syncSubmit");

	// Experimental. Keep the original wakeup timing unless explicitly requested.
	private static final boolean DEFER_WAKEUP = Boolean.getBoolean("ephemera.vulkan.deferWakeup");
	/**
	 * Opt-in. Parking after a short spin once waits run long, and hinting the workers onto another
	 * core, measured about 13% slower uncapped on an i7-14700F (Windows wakes the parked render
	 * thread late, and the hint can land on a busy or efficiency core).
	 */
	private static final boolean SMART_WAIT = Boolean.getBoolean("ephemera.vulkan.smartWait");
	private static final boolean WORKER_AFFINITY = Boolean.getBoolean("ephemera.vulkan.workerAffinity");

	private static final int RING_CAP = 16;
	private static final int RING_MASK = RING_CAP - 1;

	private static final int JOB_SUBMIT = 1;
	/** Present, then on success acquire for a later frame when an acquire semaphore is attached. */
	private static final int JOB_PRESENT = 2;
	/** Standalone acquire that tops up the queue of pre-acquired images. */
	private static final int JOB_ACQUIRE = 3;

	private static final int COND_IDLE = 0;
	private static final int COND_SUBMITTED = 1;
	private static final int COND_PRESENT_DONE = 2;
	private static final int COND_RING_SPACE = 3;
	private static final int COND_ACQUIRE_READY = 4;

	/** Base spin floor before parking so sub-80 us waits never pay OS wakeup jitter. */
	private static final long SPIN_NS = 80_000L;
	/** Adaptive spin ceiling for present waits on >4-core uncapped desktops (avoids WDDM park/unpark jitter). */
	private static final long PRESENT_SPIN_MAX_NS = 250_000L;
	/** Shorter spin window while recording/streaming so CPU time yields cleanly to encoders without OS park jitter. */
	private static final long CAPTURE_SPIN_NS = 50_000L;
	/** Safety-net park bound; every job completion unparks the waiter explicitly. */
	private static final long PARK_NS = 1_000_000L;
	/** Default warning threshold when waiting on a live async Vulkan worker (5 s). */
	private static final long DEFAULT_WORKER_WAIT_WARN_NS = 5_000_000_000L;
	/** Default hard timeout when waiting on a live async Vulkan worker stuck in a driver call (15 s). */
	private static final long DEFAULT_WORKER_WAIT_TIMEOUT_NS = 15_000_000_000L;
	/** Short timeout for subsequent teardown waits once a worker has already hit a hard timeout. */
	private static final long DEFAULT_HUNG_TEARDOWN_TIMEOUT_NS = 100_000_000L;
	/** Bounded vkAcquireNextImageKHR timeout (default 1 s so stalled WSI recovers via swapchain recreate instead of freezing 5 s). */
	private static final long ACQUIRE_TIMEOUT_NS = Math.max(250L, Math.min(10_000L,
		Long.getLong("ephemera.vulkan.acquireTimeoutMs", 1_000L))) * 1_000_000L;
	/** Threshold above which separate present/acquire native durations are logged for stall attribution. */
	private static final long SLOW_WSI_CALL_NS = 50_000_000L;
	/** Rate-limit slow-WSI warnings so a locked/occluded window never spams logs. */
	private static final long SLOW_WSI_WARN_COOLDOWN_NS = 5_000_000_000L;
	private static final java.util.concurrent.atomic.AtomicLong LAST_SLOW_WSI_WARN_NS = new java.util.concurrent.atomic.AtomicLong();

	/** Returns the configured bounded timeout (ns) for both async and synchronous swapchain acquisition. */
	public static long acquireTimeoutNs() {
		return ACQUIRE_TIMEOUT_NS;
	}

	/**
	 * Converts a synchronous {@code vkAcquireNextImageKHR} result for vanilla recovery: a bounded
	 * {@code VK_TIMEOUT} is mapped to {@code VK_ERROR_OUT_OF_DATE_KHR} so every supported Vulkan
	 * version (26.2–26.4.1) recovers via {@code SurfaceException} instead of throwing fatal
	 * {@code IllegalStateException}.
	 */
	public static int mapSyncAcquireResult(int vkResult) {
		return vkResult == VK12.VK_TIMEOUT ? KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR : vkResult;
	}

	/**
	 * Returns {@code true} when a DXGI-to-WSI handoff that drained stale pre-acquired images must
	 * immediately invalidate the swapchain (throwing recoverable {@code SurfaceException}) because
	 * draining failed ({@code < 0}) or consumed all spare swapchain images.
	 */
	public static boolean shouldInvalidateSwapchainAfterDrain(int drainedStale, int swapchainImageCount, int surfaceMinImages) {
		if (drainedStale < 0) {
			return true;
		}
		if (drainedStale == 0) {
			return false;
		}
		int spare = swapchainImageCount - Math.max(1, surfaceMinImages);
		return drainedStale >= Math.max(1, spare);
	}

	static boolean shouldLogSlowWsi(long nowNs) {
		long prev = LAST_SLOW_WSI_WARN_NS.get();
		return (prev == 0L || nowNs - prev >= SLOW_WSI_WARN_COOLDOWN_NS)
			&& LAST_SLOW_WSI_WARN_NS.compareAndSet(prev, nowNs);
	}
	/** Single park step larger than 1 s is treated as OS sleep/resume, charging 100 ms (at most 2 per wait). */
	private static final long SLEEP_JUMP_THRESHOLD_NS = 1_000_000_000L;
	private static final long SLEEP_JUMP_CHARGE_NS = 100_000_000L;
	private static final int MAX_SLEEP_JUMPS = 2;
	/** Package-private for deterministic timeout tests. */
	static volatile long workerWaitWarnNs = DEFAULT_WORKER_WAIT_WARN_NS;
	static volatile long workerWaitTimeoutNs = DEFAULT_WORKER_WAIT_TIMEOUT_NS;
	static volatile long hungTeardownTimeoutNs = DEFAULT_HUNG_TEARDOWN_TIMEOUT_NS;
	/** Set on first hard worker timeout so chained teardown awaits fail fast instead of multiplying 15 s waits. */
	private static volatile boolean workerTimedOut;
	/** Set when a bounded GPU timeline/backpressure drain times out so teardown avoids unbounded vkQueueWaitIdle. */
	private static volatile boolean gpuDrainTimedOut;
	/**
	 * With {@link #SMART_WAIT}: present waits this long, several frames in a row, mean the GPU or
	 * the presentation engine is the limit, so the render thread spins briefly and parks; the
	 * worker that finishes the job unparks it.
	 */
	static final long LONG_WAIT_NS = 150_000L;
	static final int LONG_WAIT_STREAK = 8;
	private static final long LONG_WAIT_SPIN_NS = 20_000L;
	private static final boolean LOW_CORE_CPU = Runtime.getRuntime().availableProcessors() <= 4;
	/** Render-thread-only EMA of observed present/acquire wait duration (nanoseconds). */
	private static long emaPresentWaitNs = SPIN_NS;
	private static int longWaitStreak;
	// Render thread only. An early wait and the subsequent harvest observe the same image.
	private static boolean waitedSinceHarvest;

	/** Lane 0 consumer index: advanced only after the job at {@code head & RING_MASK} has completed. */
	private static volatile long head = 0L;
	/** Lane 0 producer index: advanced after the slot at {@code tail & RING_MASK} is fully written. */
	private static volatile long tail = 0L;
	private static volatile Thread worker;
	private static volatile Thread renderWaiter;
	private static volatile boolean workerParked;
	/** Lane 1 indices and worker, used only while {@link #dualQueue} is set. */
	private static volatile long presentHead = 0L;
	private static volatile long presentTail = 0L;
	private static volatile Thread presentWorker;
	private static volatile boolean presentWorkerParked;
	private static volatile boolean presentWorkerAwaitsSubmit;
	/** Second present-capable queue owned by lane 1, or null for single-lane operation. */
	private static volatile VkQueue dualQueue;
	/** Monotonic deadline until which the workers stay warm (spinning) for an imminent Stage 2 present. */
	private static volatile long spinHoldUntilNs;
	/** Short pre-wake hold strictly for lane 0 in dual-queue mode so unpark overlaps harvest() + blit. */
	private static volatile long submitWakeHoldUntilNs;
	/** Hard upper bound on a pre-wake spin hold so a stalled render thread can never pin a core. */
	static final long MAX_SPIN_HOLD_NS = 5_000_000L;
	/** Submit-only lane 0 spin budget in dual-queue mode (default 8 us; configurable for screening). */
	private static final long SUBMIT_ONLY_SPIN_NS = Math.max(0L, Long.getLong("ephemera.vulkan.submitSpinUs", 8L)) * 1_000L;
	private static final long SUBMIT_ONLY_IDLE_SPIN_NS = Math.min(SUBMIT_ONLY_SPIN_NS, 2_000L);
	private static final long SUBMIT_PREWAKE_HOLD_NS = 60_000L;

	private static volatile long lastSubmittedIndex = Long.MIN_VALUE;
	/** Highest submit index whose native {@code vkQueueSubmit2KHR} returned success (even late after timeout). */
	private static volatile long lastAcceptedIndex = Long.MIN_VALUE;
	/** Submit index currently executing (or about to execute) native {@code vkQueueSubmit2KHR} on Lane 0, or {@code Long.MIN_VALUE}. */
	private static volatile long inFlightSubmitIndex = Long.MIN_VALUE;
	/** Render thread: newest submit queued or issued directly, which the next present waits on. */
	private static long lastEnqueuedSubmitIndex = Long.MIN_VALUE;
	/**
	 * Worker arrival timestamps are only consumed by the emulated Reflex/Ultra low-latency
	 * anchoring ({@link #submitArrivalNs}); with low latency off (or native driver Reflex
	 * pacing frames) they are dead traffic, so {@link #runSubmit} skips its three volatile
	 * writes and {@code System.nanoTime()}. Re-evaluated per present on the render thread and
	 * force-enabled by any {@link #submitArrivalNs} consumer, so timestamps are exact from the
	 * first submit after low latency activates (a consumer reading a not-yet-recorded submit
	 * falls back to its existing conservative estimate, upgraded in place next frame).
	 */
	private static volatile boolean recordSubmitArrivals;
	// Separate writers: direct arrivals are render-thread-only, worker arrivals are shared.
	private static final VarHandle ARRIVAL_WORD = MethodHandles.arrayElementVarHandle(long[].class);
	private static final long[] directArriveId = {-1L, -1L, -1L, -1L};
	private static final long[] directArriveNs = new long[4];
	private static final long[] workerArriveId = {-1L, -1L, -1L, -1L};
	private static final long[] workerArriveNs = new long[4];
	private static volatile Throwable asyncError;
	/** Retained cause of the first terminal submit failure so callers after checkAsyncError() still see why it failed. */
	private static volatile Throwable terminalSubmitError;
	/** Sticky terminal failure flag so early render-thread consumption of asyncError cannot strand lane 1. */
	private static volatile boolean submitFailed;
	private static volatile boolean uncappedPresent;
	private static volatile boolean surfaceReady;

	/** Render thread: presents queued so far. Workers count finished ones in {@link #presentDoneSeq}. */
	private static long presentEnqueuedSeq;
	private static volatile long presentDoneSeq;
	/** Worst present result since the render thread last looked; SUBOPTIMAL is cleared on read. */
	private static volatile int latestPresentResult = VK12.VK_SUCCESS;
	private static final VarHandle PRESENT_RESULT;
	private static final SwapchainAcquireQueue ACQUIRES = new SwapchainAcquireQueue();

	static {
		try {
			PRESENT_RESULT = MethodHandles.lookup().findStaticVarHandle(VulkanAsyncPresenter.class, "latestPresentResult", int.class);
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	/** Job slots of one lane (published by the volatile tail write, released by the volatile head write). */
	static final class Jobs {
		final int[] type = new int[RING_CAP];
		final VulkanQueue.Submission[] submission = new VulkanQueue.Submission[RING_CAP];
		final long[] submitIndex = new long[RING_CAP];
		final VkDevice[] device = new VkDevice[RING_CAP];
		final VkQueue[] queue = new VkQueue[RING_CAP];
		final long[] swapchain = new long[RING_CAP];
		final long[] presentSem = new long[RING_CAP];
		final int[] imageIndex = new int[RING_CAP];
		final long[] acquireSem = new long[RING_CAP];
		final long[] presentId = new long[RING_CAP];
		final int[] presentMode = new int[RING_CAP];
		/** Worker-owned snapshot. Never consult the render thread's current surface from the worker. */
		int activePresentMode;
		final long[] requiredSubmit = new long[RING_CAP];
		/** Worker-owned VkPresentInfoKHR block, see {@link #PRESENT_BLOCK_SIZE}. */
		long presentBlock;
	}

	private static final Jobs JOBS = new Jobs();
	private static final Jobs PRESENT_JOBS = new Jobs();

	// Worker-owned persistent native block: VkPresentInfoKHR + pWaitSemaphores + pSwapchains + pImageIndices
	// + acquire out index + VkPresentIdKHR and its id (chained only for NVIDIA Reflex frames)
	private static final int PRESENT_SEM_OFFSET = VkPresentInfoKHR.SIZEOF;
	private static final int PRESENT_SWAPCHAIN_OFFSET = PRESENT_SEM_OFFSET + 8;
	private static final int PRESENT_INDEX_OFFSET = PRESENT_SWAPCHAIN_OFFSET + 8;
	private static final int ACQUIRE_INDEX_OFFSET = PRESENT_INDEX_OFFSET + 4;
	private static final int PRESENT_ID_STRUCT_OFFSET = (ACQUIRE_INDEX_OFFSET + 4 + 7) & ~7;
	private static final int PRESENT_ID_VALUE_OFFSET = (PRESENT_ID_STRUCT_OFFSET + VkPresentIdKHR.SIZEOF + 7) & ~7;
	private static final int PRESENT_MODE_OFFSET = PRESENT_ID_VALUE_OFFSET + 8;
	private static final int PRESENT_MODE_VALUE_OFFSET = PRESENT_MODE_OFFSET + VkSwapchainPresentModeInfoKHR.SIZEOF;
	private static final int PRESENT_BLOCK_SIZE = PRESENT_MODE_VALUE_OFFSET + 4;

	/** Queue and swapchain calls the workers make. Replaced only by tests. */
	interface Backend {
		void submit(VulkanQueue.Submission submission);

		int present(Jobs lane, VkQueue queue, long swapchain, long semaphore, int imageIndex, long presentId);

		/** Returns {@code (result << 32) | (imageIndex & 0xFFFFFFFF)}. */
		long acquire(Jobs lane, VkDevice device, long swapchain, long semaphore);

		/** Idles a distinct presentation queue before releasing it or destroying its swapchain. */
		default void waitQueueIdle(VkQueue queue) {}
	}

	private static final Backend NATIVE = new Backend() {
		@Override
		public void submit(VulkanQueue.Submission submission) {
			submission.close();
		}

		@Override
		public int present(Jobs lane, VkQueue queue, long swapchain, long semaphore, int imageIndex, long presentId) {
			long block = presentBlock(lane);
			MemoryUtil.memPutLong(block + PRESENT_SEM_OFFSET, semaphore);
			MemoryUtil.memPutLong(block + PRESENT_SWAPCHAIN_OFFSET, swapchain);
			MemoryUtil.memPutInt(block + PRESENT_INDEX_OFFSET, imageIndex);
			MemoryUtil.memPutLong(block + PRESENT_ID_VALUE_OFFSET, presentId);
			long next = presentId != 0L && VulkanNativeLowLatency.chainsPresentIds() ? block + PRESENT_ID_STRUCT_OFFSET : 0L;
			if (lane.activePresentMode >= 0) {
				MemoryUtil.memPutInt(block + PRESENT_MODE_VALUE_OFFSET, lane.activePresentMode);
				MemoryUtil.memPutAddress(block + PRESENT_MODE_OFFSET + VkSwapchainPresentModeInfoKHR.PNEXT, next);
				next = block + PRESENT_MODE_OFFSET;
			}
			MemoryUtil.memPutAddress(block + VkPresentInfoKHR.PNEXT, next);
			VulkanNativeLowLatency.markPresent(presentId, true);
			int result = KHRSwapchain.nvkQueuePresentKHR(queue, block);
			VulkanNativeLowLatency.markPresent(presentId, false);
			return result;
		}

		@Override
		public long acquire(Jobs lane, VkDevice device, long swapchain, long semaphore) {
			long pIndex = presentBlock(lane) + ACQUIRE_INDEX_OFFSET;
			MemoryUtil.memPutInt(pIndex, -1);
			int result = KHRSwapchain.nvkAcquireNextImageKHR(device, swapchain, ACQUIRE_TIMEOUT_NS, semaphore, 0L, pIndex);
			return pack(result, MemoryUtil.memGetInt(pIndex));
		}

		@Override
		public void waitQueueIdle(VkQueue queue) {
			if (queue != null) {
				VulkanQueueWait.Result res = VulkanQueueWait.waitQueueBounded(
					queue.getDevice(), queue, null, VulkanQueueWait.TEARDOWN_WAIT_NS, "Vulkan dual queue teardown");
				if (res != VulkanQueueWait.Result.OK) {
					throw new IllegalStateException("Bounded dual-queue wait failed (" + res + ")");
				}
			}
		}
	};

	private static volatile Backend backend = NATIVE;
	/** Tests only: makes both worker loops return. */
	private static volatile boolean stopWorkers;
	private static volatile Runnable workerSetup = VulkanAsyncPresenter::setUpNativeWorker;
	/** Runs on the render thread before a worker starts. */
	private static volatile Runnable beforeWorkerStart = Win32DisplayRuntime::noteRenderThreadProcessor;

	// Job outputs harvested by the render thread
	private static int outPresentResult = VK12.VK_SUCCESS;
	private static boolean outAcquired;
	private static int outAcquireResult = VK12.VK_SUCCESS;
	private static int outAcquiredImageIndex = -1;
	private static int outAcquiredSemIndex = -1;
	private static volatile long outPresentNs;
	private static volatile long outAcquireNs;

	private static volatile boolean deepPipeline;

	private VulkanAsyncPresenter() {}

	public static void setDeepPipeline(boolean deep) {
		deepPipeline = deep;
	}

	public static boolean isDeepPipeline() {
		return deepPipeline && isActive();
	}

	/** Capability check: modern sync is active and async present has not been disabled via property. */
	public static boolean isEnabled() {
		return !DISABLED && VulkanModernCapabilities.modernSyncActive();
	}

	/** True while a ready surface uses async presentation, including free-running Latest Ready. */
	public static boolean isActive() {
		return isEnabled() && uncappedPresent && surfaceReady;
	}

	/**
	 * Async submit only pays off when present is async too (uncapped modes). Under VSync the
	 * vanilla present drains the queue right after each submit, so queuing would only add the
	 * render and worker spin. Submits issued directly always drain queued jobs first.
	 */
	public static boolean isAsyncSubmitEnabled() {
		return !SYNC_SUBMIT && uncappedPresent && isEnabled();
	}

	/** Render thread: updates the live swapchain present mode and readiness state. */
	public static void setSurfaceActive(boolean uncapped, boolean ready) {
		// A new or reconfigured surface has no two-image lead until dispatch establishes it.
		deepPipeline = false;
		uncappedPresent = uncapped;
		surfaceReady = ready;
	}

	/**
	 * Render thread: routes presents and acquires to a second queue on lane 1, or back to lane 0
	 * with {@code null}. Drains both lanes first, so no job ever runs on the old queue afterwards.
	 */
	public static void setDualQueue(VkQueue queue) {
		VkQueue prev = dualQueue;
		if (queue == prev) {
			return;
		}
		awaitIdle();
		if (prev != null) {
			if (workerTimedOut) {
				dualQueue = queue;
				throw new IllegalStateException("Skipping dual-queue teardown wait after async Vulkan worker timeout");
			}
			// Vanilla destroySwapchain() only idles graphicsQueue(); drain any pending present
			// semaphore waits on the distinct presentation queue via bounded fence wait before
			// releasing it or destroying swapchain resources.
			try {
				backend.waitQueueIdle(prev);
			} catch (Throwable t) {
				LOGGER.error("Failed to idle Vulkan dual presentation queue during teardown: {}", t.toString());
				if (asyncError == null) {
					asyncError = t;
				}
				if (terminalSubmitError == null) {
					terminalSubmitError = t;
				}
				submitFailed = true;
				dualQueue = queue;
				checkAsyncError();
			}
		}
		dualQueue = queue;
	}

	public static boolean isDualQueueActive() {
		return dualQueue != null;
	}

	private static void setUpNativeWorker() {
		if ("Ephemera-VkPresent2".equals(Thread.currentThread().getName())) {
			Win32DisplayRuntime.boostPresentLaneHighQoS();
		} else {
			Win32DisplayRuntime.boostCurrentThreadHighQoS();
		}
		if (WORKER_AFFINITY) {
			Win32DisplayRuntime.preferCoreAwayFromRenderThread();
		}
	}

	private static Thread ensureWorker(boolean presentLane) {
		Thread t = presentLane ? presentWorker : worker;
		if (t != null && t.isAlive()) {
			return t;
		}
		synchronized (VulkanAsyncPresenter.class) {
			t = presentLane ? presentWorker : worker;
			if (t != null && t.isAlive()) {
				return t;
			}
			beforeWorkerStart.run();
			t = new Thread(() -> runLoop(presentLane), presentLane ? "Ephemera-VkPresent2" : "Ephemera-VkPresent");
			t.setDaemon(true);
			t.setPriority(Thread.MAX_PRIORITY);
			t.start();
			if (presentLane) {
				presentWorker = t;
			} else {
				worker = t;
			}
			return t;
		}
	}

	/**
	 * Queues {@code submission.close()} ({@code vkQueueSubmit2KHR}) behind all earlier submits.
	 * Render thread only. The submission must not be touched again by the caller.
	 */
	public static void enqueueSubmit(VulkanQueue.Submission submission, long submitIndex) {
		checkAsyncError();
		if (submitFailed) {
			throw new IllegalStateException("Async Vulkan queue submission previously failed before submit index " + submitIndex, terminalSubmitError);
		}
		long t = tail;
		if (t - head >= RING_CAP) {
			awaitCondition(COND_RING_SPACE, 0L);
		}
		int i = (int) (t & RING_MASK);
		JOBS.type[i] = JOB_SUBMIT;
		JOBS.submission[i] = submission;
		JOBS.submitIndex[i] = submitIndex;
		lastEnqueuedSubmitIndex = submitIndex;
		tail = t + 1;
		wake(false);
	}

	/**
	 * Queues {@code vkQueuePresentKHR} and, when {@code acquireSemaphore} is set, a following
	 * {@code vkAcquireNextImageKHR} whose result joins the pre-acquired image queue. Render thread
	 * only; the caller must not touch the present queue or {@code swapchain} until
	 * {@link #awaitIdle()} or a drain.
	 */
	public static void dispatch(VkDevice device, VkQueue presentQueue, long swapchain,
								long presentSemaphore, int presentImageIndex,
								long acquireSemaphore, int acquireSemaphoreIndex, long presentId) {
		dispatch(device, presentQueue, swapchain, presentSemaphore, presentImageIndex, acquireSemaphore,
			acquireSemaphoreIndex, presentId, -1);
	}

	public static void dispatch(VkDevice device, VkQueue presentQueue, long swapchain,
								long presentSemaphore, int presentImageIndex,
								long acquireSemaphore, int acquireSemaphoreIndex, long presentId, int presentMode) {
		checkAsyncError();
		if (acquireSemaphore != 0L && !ACQUIRES.offer(acquireSemaphoreIndex)) {
			throw new IllegalStateException("Too many swapchain images acquired ahead");
		}
		VkQueue lane1 = dualQueue;
		boolean presentLane = lane1 != null;
		Jobs jobs = reserveSlot(presentLane);
		int i = (int) ((presentLane ? presentTail : tail) & RING_MASK);
		jobs.type[i] = JOB_PRESENT;
		jobs.device[i] = device;
		jobs.queue[i] = presentLane ? lane1 : presentQueue;
		jobs.swapchain[i] = swapchain;
		jobs.presentSem[i] = presentSemaphore;
		jobs.imageIndex[i] = presentImageIndex;
		jobs.acquireSem[i] = acquireSemaphore;
		jobs.presentId[i] = presentId;
		jobs.presentMode[i] = presentMode;
		jobs.requiredSubmit[i] = lastEnqueuedSubmitIndex;
		presentEnqueuedSeq++;
		publishSlot(presentLane);
	}

	/** Queues one more acquire on the present lane, keeping two images ahead. Render thread only. */
	public static void enqueueAcquire(VkDevice device, long swapchain, long acquireSemaphore, int acquireSemaphoreIndex) {
		checkAsyncError();
		if (!ACQUIRES.offer(acquireSemaphoreIndex)) {
			throw new IllegalStateException("Too many swapchain images acquired ahead");
		}
		boolean presentLane = dualQueue != null;
		Jobs jobs = reserveSlot(presentLane);
		int i = (int) ((presentLane ? presentTail : tail) & RING_MASK);
		jobs.type[i] = JOB_ACQUIRE;
		jobs.device[i] = device;
		jobs.queue[i] = null;
		jobs.swapchain[i] = swapchain;
		jobs.acquireSem[i] = acquireSemaphore;
		publishSlot(presentLane);
	}

	private static Jobs reserveSlot(boolean presentLane) {
		long t = presentLane ? presentTail : tail;
		long h = presentLane ? presentHead : head;
		if (t - h >= RING_CAP) {
			awaitCondition(COND_RING_SPACE, presentLane ? 1L : 0L);
		}
		return presentLane ? PRESENT_JOBS : JOBS;
	}

	private static void publishSlot(boolean presentLane) {
		if (presentLane) {
			presentTail = presentTail + 1;
		} else {
			tail = tail + 1;
		}
		wake(presentLane);
	}

	private static void wake(boolean presentLane) {
		Thread w = ensureWorker(presentLane);
		if (presentLane ? presentWorkerParked : workerParked) {
			LockSupport.unpark(w);
		}
	}

	/** Pre-acquired images queued or ready, not yet popped by a blit. */
	public static int outstandingAcquires() {
		return ACQUIRES.outstanding();
	}

	public static boolean hasPendingAcquire() {
		return ACQUIRES.pending();
	}

	/** Records a direct render-thread {@code vkQueueSubmit2KHR} completion for Reflex anchoring and present ordering. */
	public static void recordDirectSubmitArrival(long submitIndex, long nowNs) {
		int s = (int) (submitIndex & 3L);
		directArriveId[s] = submitIndex;
		directArriveNs[s] = nowNs;
		lastEnqueuedSubmitIndex = submitIndex;
		if (submitIndex > lastAcceptedIndex) {
			lastAcceptedIndex = submitIndex;
		}
		// Direct submits run with both lanes idle, so no worker writes this concurrently.
		if (!submitFailed && submitIndex > lastSubmittedIndex) {
			lastSubmittedIndex = submitIndex;
		}
	}

	/** Returns the monotonic timestamp when {@code submitIndex}'s {@code vkQueueSubmit2KHR} finished, or 0 if not yet arrived. */
	public static long submitArrivalNs(long submitIndex) {
		if (submitIndex < 0L) {
			return 0L;
		}
		// A consumer exists, so keep recording exact worker arrivals even if the config flipped
		// on since the last per-present refresh.
		recordSubmitArrivals = true;
		int s = (int) (submitIndex & 3L);
		if (directArriveId[s] == submitIndex) {
			return directArriveNs[s];
		}
		if ((long) ARRIVAL_WORD.getVolatile(workerArriveId, s) == submitIndex) {
			long arrival = (long) ARRIVAL_WORD.getVolatile(workerArriveNs, s);
			// The worker may have recycled the slot while this read was in progress.
			if ((long) ARRIVAL_WORD.getVolatile(workerArriveId, s) == submitIndex) {
				return arrival;
			}
		}
		return 0L;
	}

	/** Resets the submitted-index watermark when a {@code VulkanCommandEncoder} is destroyed. */
	public static void resetSubmittedIndex() {
		submitFailed = false;
		terminalSubmitError = null;
		workerTimedOut = false;
		// Preserve gpuDrainTimedOut across encoder destroy so subsequent VulkanGpuSurface.close()
		// still skips blocking GPU waits if DXGI teardown just observed a GPU drain timeout.
		lastSubmittedIndex = Long.MIN_VALUE;
		lastAcceptedIndex = Long.MIN_VALUE;
		inFlightSubmitIndex = Long.MIN_VALUE;
		lastEnqueuedSubmitIndex = Long.MIN_VALUE;
		Arrays.fill(directArriveId, -1L);
		Arrays.fill(workerArriveId, -1L);
	}

	/** True once {@code vkQueueSubmit2KHR} has been issued for {@code submitIndex} (or nothing is queued and nothing failed). */
	public static boolean isSubmitted(long submitIndex) {
		return lastSubmittedIndex >= submitIndex || (head == tail && !submitFailed);
	}

	/** True after a render-queue submit failure poisoned subsequent submissions on this encoder. */
	public static boolean isSubmitFailed() {
		return submitFailed;
	}

	/** First retained cause of a terminal submit failure on this encoder, or null if none occurred. */
	public static Throwable terminalSubmitError() {
		return terminalSubmitError;
	}

	/** True while Lane 0 is alive, non-failed, and still has queued submissions that include {@code targetSubmitIndex}. */
	public static boolean isSubmitPendingFor(long targetSubmitIndex) {
		if (submitFailed || lastSubmittedIndex >= targetSubmitIndex || head == tail) {
			return false;
		}
		Thread w = worker;
		return w != null && w.isAlive();
	}

	/** Highest submit index successfully handed to {@code vkQueueSubmit2KHR} on Lane 0. */
	public static long lastSubmittedIndex() {
		return lastSubmittedIndex;
	}

	/** Highest submit index whose native {@code vkQueueSubmit2KHR} returned success (including late completions). */
	public static long lastAcceptedIndex() {
		return lastAcceptedIndex;
	}

	/**
	 * True only when {@code submitIndex} is positively known NOT to have been accepted by native
	 * {@code vkQueueSubmit2KHR} and is not currently inside native submission. Conservative: preserves
	 * any in-flight or late-succeeding submit so GPU-referenced imports are never prematurely freed.
	 */
	public static boolean isSubmitPositivelyUnpublished(long submitIndex) {
		if (!submitFailed) {
			return false;
		}
		long inFlight = inFlightSubmitIndex;
		if (inFlight != Long.MIN_VALUE && submitIndex == inFlight) {
			return false;
		}
		return submitIndex > lastAcceptedIndex;
	}

	/** True when both async lanes have drained all queued work. */
	public static boolean isIdle() {
		return idle();
	}

	/** True after a worker hit a hard timeout and has not yet drained back to idle. */
	public static boolean isWorkerTimedOut() {
		return workerTimedOut;
	}

	/** Marks that a bounded GPU timeline/backpressure drain timed out so teardown skips unbounded queue-idle waits. */
	public static void markGpuDrainTimedOut() {
		gpuDrainTimedOut = true;
	}

	/** Clears the GPU drain timeout flag once subsequent timeline/queue progress is confirmed. */
	public static void clearGpuDrainTimedOut() {
		gpuDrainTimedOut = false;
	}

	/** True after a bounded GPU timeline/backpressure drain timed out and has not yet recovered. */
	public static boolean isGpuDrainTimedOut() {
		return gpuDrainTimedOut;
	}

	/** Concise snapshot of worker and queue state for stall diagnostics and timeout reports. */
	public static String describeState() {
		Thread w = worker;
		Thread p = presentWorker;
		Throwable err = asyncError;
		return "lane0=" + head + "/" + tail
			+ (w == null ? "(none)" : w.isAlive() ? (workerParked ? "(parked)" : "(busy)") : "(dead)")
			+ ", dual=" + (dualQueue != null)
			+ ", lane1=" + presentHead + "/" + presentTail
			+ (p == null ? "(none)" : p.isAlive() ? (presentWorkerParked ? "(parked)" : "(busy)") : "(dead)")
			+ ", lastEnq=" + lastEnqueuedSubmitIndex
			+ ", lastSub=" + lastSubmittedIndex
			+ ", submitFailed=" + submitFailed
			+ ", timedOut=" + workerTimedOut
			+ ", presRes=" + latestPresentResult
			+ ", acqOutstanding=" + ACQUIRES.outstanding()
			+ (err != null ? ", err=" + err.getClass().getSimpleName() + ": " + err.getMessage() : "");
	}

	/** Waits until {@code vkQueueSubmit2KHR} has been issued for {@code targetSubmitIndex}. */
	public static void awaitSubmitted(long targetSubmitIndex) {
		if (!isSubmitted(targetSubmitIndex)) {
			awaitCondition(COND_SUBMITTED, targetSubmitIndex);
		}
		checkAsyncError();
		if (submitFailed && lastSubmittedIndex < targetSubmitIndex) {
			throw new IllegalStateException(
				"Async Vulkan queue submission failed before submit index " + targetSubmitIndex, terminalSubmitError);
		}
	}

	/** Waits until every queued job on both lanes has finished touching its queue and the swapchain. */
	public static void awaitIdle() {
		if (head != tail || presentHead != presentTail) {
			awaitCondition(COND_IDLE, 0L);
		}
		if (idle()) {
			workerTimedOut = false;
		}
		checkAsyncError();
	}

	/**
	 * Waits for every queued present to complete without consuming any acquired image, so a later
	 * {@link #harvest()} inside {@code blitFromTexture} returns immediately with zero post-input
	 * stall (used by Ultra 1-frame-in-flight low-latency mode).
	 */
	public static boolean awaitPresentDone() {
		long target = presentEnqueuedSeq;
		if (presentDoneSeq >= target || idle()) {
			return false;
		}
		awaitCondition(COND_PRESENT_DONE, target);
		checkAsyncError();
		return true;
	}

	/**
	 * Pops the oldest pre-acquired swapchain image: no wait when one is already ready (two-deep
	 * uncapped mode), otherwise waits only until the oldest queued acquire finishes. Also picks up
	 * the worst present result since the last harvest.
	 */
	public static void harvest() {
		awaitAcquireReady();
		if (!waitedSinceHarvest) {
			longWaitStreak = 0;
			if (!LOW_CORE_CPU && emaPresentWaitNs > SPIN_NS) {
				// Acquire already completed in background: decay adaptive spin budget back toward SPIN_NS.
				emaPresentWaitNs = Math.max(SPIN_NS, (emaPresentWaitNs * 7L) >>> 3);
			}
		}
		waitedSinceHarvest = false;
		outPresentResult = takePresentResult();
		if (ACQUIRES.poll()) {
			outAcquired = ACQUIRES.lastAcquired();
			outAcquireResult = ACQUIRES.lastResult();
			outAcquiredImageIndex = ACQUIRES.lastImage();
			outAcquiredSemIndex = ACQUIRES.lastSemaphore();
		} else {
			outAcquired = false;
			outAcquireResult = VK12.VK_SUCCESS;
			outAcquiredImageIndex = -1;
			outAcquiredSemIndex = -1;
		}
		checkAsyncError();
	}

	/** Reads the worst present result; a SUBOPTIMAL report is consumed, errors stay until a drain. */
	private static int takePresentResult() {
		int result = latestPresentResult;
		if (result == KHRSwapchain.VK_SUBOPTIMAL_KHR) {
			PRESENT_RESULT.compareAndSet(KHRSwapchain.VK_SUBOPTIMAL_KHR, VK12.VK_SUCCESS);
		}
		return result;
	}

	/**
	 * Render thread: drains both lanes and hands every acquired-but-unconsumed semaphore index to
	 * {@code signaled}, which must wait on it before the swapchain changes or the semaphore is
	 * reused. Returns how many there were.
	 */
	public static int drainAcquires(IntConsumer signaled) {
		return drainAcquires(signaled, null);
	}

	/**
	 * Render thread: drains both lanes, handing signaled semaphores to {@code signaled} and
	 * unsignaled/failed semaphores to {@code unsignaled} (when non-null) so callers can free
	 * their semaphore pool slots immediately.
	 */
	public static int drainAcquires(IntConsumer signaled, IntConsumer unsignaled) {
		awaitIdle();
		waitedSinceHarvest = false;
		int count = ACQUIRES.drain(VK12.VK_SUCCESS, KHRSwapchain.VK_SUBOPTIMAL_KHR, signaled, unsignaled);
		latestPresentResult = VK12.VK_SUCCESS;
		presentEnqueuedSeq = presentDoneSeq;
		return count;
	}

	public static int presentResult() { return outPresentResult; }
	public static boolean acquired() { return outAcquired; }
	public static int acquireResult() { return outAcquireResult; }
	public static int acquiredImageIndex() { return outAcquiredImageIndex; }
	public static int acquiredSemIndex() { return outAcquiredSemIndex; }
	public static long presentNs() { return outPresentNs; }
	public static long acquireNs() { return outAcquireNs; }

	private static void checkAsyncError() {
		Throwable err = asyncError;
		if (err == null) {
			return;
		}
		asyncError = null;
		if (err instanceof RuntimeException re) {
			throw re;
		}
		if (err instanceof Error e) {
			throw e;
		}
		throw new RuntimeException("Async Vulkan queue submission failed", err);
	}

	/**
	 * Render thread, once per present: worker arrival timestamps are only read by Ephemera's
	 * emulated Reflex/Ultra pre-frame anchoring, so enable recording exactly when that path can
	 * consume them (driver-native Reflex paces frames itself and never reads them).
	 */
	public static void refreshArrivalRecording() {
		EphemeraConfig.VulkanLowLatencyMode mode = EphemeraCommon.config().backendVulkanLowLatency;
		boolean need = mode == EphemeraConfig.VulkanLowLatencyMode.REFLEX
			|| mode == EphemeraConfig.VulkanLowLatencyMode.ULTRA;
		if (need && (VulkanNativeLowLatency.blocksDxgi() || VulkanAntiLag.available())) {
			need = false;
		}
		recordSubmitArrivals = need;
	}

	/** Wait for the oldest image without transferring its semaphore or consuming its result. */
	public static boolean awaitAcquireReady() {
		if (!ACQUIRES.ready() && ACQUIRES.pending() && !idle()) {
			awaitCondition(COND_ACQUIRE_READY, 0L);
			waitedSinceHarvest = true;
			return true;
		}
		return false;
	}

	private static boolean idle() {
		return head == tail && presentHead == presentTail;
	}

	private static boolean conditionMet(int cond, long arg) {
		return switch (cond) {
			case COND_SUBMITTED -> lastSubmittedIndex >= arg || head == tail;
			case COND_PRESENT_DONE -> presentDoneSeq >= arg || idle();
			case COND_ACQUIRE_READY -> ACQUIRES.ready() || idle();
			case COND_RING_SPACE -> arg == 0L ? tail - head < RING_CAP : presentTail - presentHead < RING_CAP;
			default -> idle();
		};
	}

	private static boolean workersAlive(int cond, long arg) {
		boolean lane0Busy = head != tail;
		boolean lane1Busy = presentHead != presentTail;
		if (cond == COND_RING_SPACE) {
			lane0Busy = arg == 0L;
			lane1Busy = arg != 0L;
		}
		Thread w = worker;
		Thread p = presentWorker;
		return (!lane0Busy || (w != null && w.isAlive())) && (!lane1Busy || (p != null && p.isAlive()));
	}

	/**
	 * Spin-then-park wait. {@code renderWaiter} is published before the condition is rechecked,
	 * and the workers read it after their volatile state writes, so a wakeup can never be lost.
	 */
	private static void awaitCondition(int cond, long arg) {
		boolean presentWait = cond == COND_PRESENT_DONE || cond == COND_ACQUIRE_READY;
		if (conditionMet(cond, arg)) {
			if (presentWait && !LOW_CORE_CPU && emaPresentWaitNs > SPIN_NS) {
				emaPresentWaitNs = Math.max(SPIN_NS, (emaPresentWaitNs * 7L) >>> 3);
			}
			return;
		}
		boolean park = false;
		if (!DEFER_WAKEUP) {
			renderWaiter = Thread.currentThread();
		}
		boolean recorded = PerformanceRecorder.recording() && RenderSystem.isOnRenderThread();
		if (recorded) PerformanceRecorder.enter(FrameRecorder.WAIT);
		try {
			long start = System.nanoTime();
			long spinBudget;
			if (CaptureOptimizationService.isCaptureActive()) {
				spinBudget = CAPTURE_SPIN_NS;
			} else if (presentWait && !LOW_CORE_CPU && uncappedPresent) {
				spinBudget = SMART_WAIT && longWaitStreak >= LONG_WAIT_STREAK
					? LONG_WAIT_SPIN_NS
					: Math.max(SPIN_NS, Math.min(PRESENT_SPIN_MAX_NS, (emaPresentWaitNs * 5L) >>> 2));
			} else {
				spinBudget = SPIN_NS;
			}
			int spins = 0;
			boolean warned = false;
			int sleepJumpsForgiven = 0;
			long accountedWaitNs = 0L;
			long lastTickNs = start;
			while (!conditionMet(cond, arg)) {
				if (park) {
					if (!workersAlive(cond, arg)) {
						// Crash instead of freezing the render thread forever on a dead worker.
						IllegalStateException deadErr = new IllegalStateException(
							"Ephemera Vulkan submit worker is not running (" + describeState() + ")",
							asyncError != null ? asyncError : terminalSubmitError);
						if (terminalSubmitError == null) {
							terminalSubmitError = deadErr;
						}
						submitFailed = true;
						workerTimedOut = true;
						throw deadErr;
					}
					long nowNs = System.nanoTime();
					long deltaNs = Math.max(0L, nowNs - lastTickNs);
					lastTickNs = nowNs;
					if (deltaNs > SLEEP_JUMP_THRESHOLD_NS && sleepJumpsForgiven < MAX_SLEEP_JUMPS) {
						sleepJumpsForgiven++;
						accountedWaitNs += SLEEP_JUMP_CHARGE_NS;
					} else {
						accountedWaitNs += deltaNs;
					}
					long warnThreshold = workerWaitWarnNs;
					if (!warned && !workerTimedOut && accountedWaitNs >= warnThreshold) {
						warned = true;
						LOGGER.warn("Waiting {} ms for Vulkan async worker (cond={}, arg={}, {})",
							accountedWaitNs / 1_000_000L, cond, arg, describeState());
					}
					long hardTimeout = workerTimedOut ? hungTeardownTimeoutNs : workerWaitTimeoutNs;
					if (accountedWaitNs >= hardTimeout) {
						String msg = "Timed out after " + (accountedWaitNs / 1_000_000L)
							+ " ms waiting for Vulkan async worker (cond=" + cond + ", arg=" + arg + ", " + describeState() + ")";
						LOGGER.error(msg);
						IllegalStateException timeoutErr = new IllegalStateException(
							msg, asyncError != null ? asyncError : terminalSubmitError);
						if (terminalSubmitError == null) {
							terminalSubmitError = timeoutErr;
						}
						submitFailed = true;
						workerTimedOut = true;
						throw timeoutErr;
					}
					LockSupport.parkNanos(VulkanAsyncPresenter.class, PARK_NS);
				} else {
					Thread.onSpinWait();
					if ((++spins & 31) == 0 && System.nanoTime() - start >= spinBudget) {
						if (DEFER_WAKEUP) {
							// Skip wakeups during short spins. The loop rechecks the condition
							// after publication, before the first park can consume a permit.
							renderWaiter = Thread.currentThread();
						}
						lastTickNs = System.nanoTime();
						accountedWaitNs = Math.min(Math.max(0L, lastTickNs - start), spinBudget + SLEEP_JUMP_CHARGE_NS);
						park = true;
					}
				}
			}
			if (idle()) {
				workerTimedOut = false;
			}
			if (warned) {
				LOGGER.warn("Vulkan async worker wait recovered after {} ms (cond={}, {})",
					accountedWaitNs / 1_000_000L, cond, describeState());
			}
			if (presentWait && !LOW_CORE_CPU) {
				long waited = System.nanoTime() - start;
				if (waited > 0L && waited < 2_000_000L) {
					long nextEma = (emaPresentWaitNs * 7L + waited) >>> 3;
					emaPresentWaitNs = Math.max(SPIN_NS, Math.min(PRESENT_SPIN_MAX_NS, nextEma));
				}
				longWaitStreak = nextLongWaitStreak(longWaitStreak, waited);
			}
		} finally {
			if (recorded) PerformanceRecorder.exit();
			if (!DEFER_WAKEUP || park) {
				renderWaiter = null;
			}
		}
	}

	/** Consecutive present waits longer than {@link #LONG_WAIT_NS}; one short wait resets it. */
	static int nextLongWaitStreak(int streak, long waitedNs) {
		return waitedNs >= LONG_WAIT_NS ? Math.min(LONG_WAIT_STREAK, streak + 1) : 0;
	}

	/**
	 * Pre-wakes already-running async workers immediately before the Stage 2 spin tail so
	 * {@code dispatch()} does not pay an OS thread-unpark delay right after precision pacing.
	 */
	public static void holdSpinUntil(long deadlineNs) {
		if (LOW_CORE_CPU || !surfaceReady || !uncappedPresent) {
			return;
		}
		Thread w = worker;
		if (w == null) {
			return;
		}
		spinHoldUntilNs = deadlineNs;
		if (workerParked) {
			LockSupport.unpark(w);
		}
		Thread p = presentWorker;
		if (p != null && dualQueue != null && presentWorkerParked) {
			LockSupport.unpark(p);
		}
	}

	/**
	 * Pre-wakes lane 0 at the start of {@code blitFromTexture} in dual-queue mode so the OS thread
	 * unpark overlaps {@code harvest()} and swapchain blit recording instead of delaying
	 * {@code enqueueSubmit()}.
	 */
	public static void preWakeSubmitLane() {
		if (LOW_CORE_CPU || dualQueue == null || !surfaceReady || !uncappedPresent) {
			return;
		}
		Thread w = worker;
		if (w == null) {
			return;
		}
		submitWakeHoldUntilNs = System.nanoTime() + SUBMIT_PREWAKE_HOLD_NS;
		if (workerParked) {
			LockSupport.unpark(w);
		}
	}

	/** Pure worker parking rule: parks only after its base spin AND any bounded Stage 2 hold expire. */
	public static boolean shouldParkWorker(long nowNs, long spinStartNs, long workerSpinNs, long holdUntilNs) {
		if (nowNs - spinStartNs < workerSpinNs) {
			return false;
		}
		if (holdUntilNs == 0L) {
			return true;
		}
		long holdRemaining = holdUntilNs - nowNs;
		return holdRemaining <= 0L || holdRemaining > MAX_SPIN_HOLD_NS;
	}

	/** Brief worker spin before parking so back-to-back uncapped submits skip OS unpark jitter. */
	private static final long WORKER_SPIN_NS = LOW_CORE_CPU ? 40_000L : 80_000L;
	private static final long CAPTURE_WORKER_SPIN_NS = 40_000L;

	// After repeated idle gaps the next frame is far enough away that the full
	// spin only burns CPU. Keep the full window between submit and present.
	static long idleSpinNs(boolean capture, boolean afterSubmit, int misses) {
		long normal = capture ? CAPTURE_WORKER_SPIN_NS : WORKER_SPIN_NS;
		return !afterSubmit && misses >= 8 ? 20_000L : normal;
	}

	private static void runLoop(boolean presentLane) {
		try {
			workerSetup.run();
		} catch (Throwable t) {
			LOGGER.debug("Vulkan present worker setup failed: {}", t.toString());
		}
		Jobs jobs = presentLane ? PRESENT_JOBS : JOBS;
		boolean capturePrio = false;
		int idleMisses = 0;
		boolean afterSubmit = false;
		while (!stopWorkers) {
			boolean wantCapturePrio = CaptureOptimizationService.isCaptureActive();
			if (wantCapturePrio != capturePrio) {
				capturePrio = wantCapturePrio;
				try {
					Thread.currentThread().setPriority(capturePrio ? Thread.NORM_PRIORITY + 1 : Thread.MAX_PRIORITY);
				} catch (SecurityException ignored) {
				}
			}
			long h = presentLane ? presentHead : head;
			if (h == (presentLane ? presentTail : tail)) {
				long spinStart = System.nanoTime();
				boolean submitOnly = !presentLane && dualQueue != null;
				long workerSpin = submitOnly
					? (idleMisses >= 4 ? SUBMIT_ONLY_IDLE_SPIN_NS : SUBMIT_ONLY_SPIN_NS)
					: idleSpinNs(capturePrio, afterSubmit, idleMisses);
				boolean parked = false;
				int spins = 0;
				while (h == (presentLane ? presentTail : tail) && !stopWorkers) {
					Thread.onSpinWait();
					if ((++spins & 31) == 0) {
						long hold = presentLane ? spinHoldUntilNs : Math.max(spinHoldUntilNs, submitWakeHoldUntilNs);
						if (shouldParkWorker(System.nanoTime(), spinStart, workerSpin, hold)) {
							setParked(presentLane, true);
							hold = presentLane ? spinHoldUntilNs : Math.max(spinHoldUntilNs, submitWakeHoldUntilNs);
							if (h == (presentLane ? presentTail : tail)
								&& shouldParkWorker(System.nanoTime(), spinStart, workerSpin, hold)) {
								parked = true;
								LockSupport.park(VulkanAsyncPresenter.class);
							}
							setParked(presentLane, false);
							break;
						}
					}
				}
				if (submitOnly || !afterSubmit) {
					idleMisses = parked ? Math.min(8, idleMisses + 1) : 0;
				}
				continue;
			}
			int i = (int) (h & RING_MASK);
			afterSubmit = jobs.type[i] == JOB_SUBMIT;
			switch (jobs.type[i]) {
				case JOB_SUBMIT -> runSubmit(i);
				case JOB_PRESENT -> runPresent(jobs, i, presentLane);
				default -> runAcquire(jobs, i);
			}
			if (presentLane) {
				presentHead = h + 1;
			} else {
				head = h + 1;
			}
			Thread waiter = renderWaiter;
			if (waiter != null) {
				LockSupport.unpark(waiter);
			}
		}
	}

	private static void setParked(boolean presentLane, boolean parked) {
		if (presentLane) {
			presentWorkerParked = parked;
		} else {
			workerParked = parked;
		}
	}

	private static void runSubmit(int i) {
		VulkanQueue.Submission submission = JOBS.submission[i];
		long submitIndex = JOBS.submitIndex[i];
		JOBS.submission[i] = null;
		// Dekker ordering with awaitCondition timeout (submitFailed = true) and isSubmitPositivelyUnpublished():
		// publish inFlightSubmitIndex BEFORE reading submitFailed so a concurrent timeout can never
		// classify a submit that entered native vkQueueSubmit2KHR as positively unpublished.
		inFlightSubmitIndex = submitIndex;
		if (submitFailed) {
			inFlightSubmitIndex = Long.MIN_VALUE;
			Thread p = presentWorker;
			if (p != null) {
				LockSupport.unpark(p);
			}
			return;
		}
		long t0 = VulkanDiagTracker.ENABLED ? System.nanoTime() : 0L;
		long c0 = VulkanDiagTracker.ENABLED ? Win32DisplayRuntime.currentThreadCycles() : 0L;
		boolean submitted = false;
		try {
			backend.submit(submission);
			submitted = true;
		} catch (Throwable t) {
			LOGGER.error("Async vkQueueSubmit2KHR failed for submit index {}", submitIndex, t);
			if (asyncError == null) {
				asyncError = t;
			}
			if (terminalSubmitError == null) {
				terminalSubmitError = t;
			}
			submitFailed = true;
		} finally {
			// Always publish accepted native submissions BEFORE clearing inFlightSubmitIndex,
			// even if submitFailed was armed concurrently by a render-thread timeout.
			if (submitted && submitIndex > lastAcceptedIndex) {
				lastAcceptedIndex = submitIndex;
			}
			inFlightSubmitIndex = Long.MIN_VALUE;
		}
		if (VulkanDiagTracker.ENABLED) {
			long dt = System.nanoTime() - t0;
			long dc = Math.max(0L, Win32DisplayRuntime.currentThreadCycles() - c0);
			VulkanDiagTracker.recordWorkerSubmit(dt, dc, Win32DisplayRuntime.currentProcessorNumber());
		}
		if (submitted && !submitFailed) {
			// Publishing the arrival costs two fences plus a nanoTime(); skip entirely unless an
			// emulated Reflex/Ultra consumer is anchored to these timestamps. Slots hold past
			// submit indexes until their 4-entry cycle rewrites them, and submit indexes are
			// monotonically increasing per encoder (reset only on encoder destroy), so a disabled
			// gap can never serve a stale timestamp to a later submitIndex query.
			if (recordSubmitArrivals) {
				int s = (int) (submitIndex & 3L);
				ARRIVAL_WORD.setVolatile(workerArriveId, s, -1L);
				ARRIVAL_WORD.setVolatile(workerArriveNs, s, System.nanoTime());
				ARRIVAL_WORD.setVolatile(workerArriveId, s, submitIndex);
			}
			// Only publish lastSubmittedIndex after successful submission so lane 1 never waits
			// on an unsignaled present binary semaphore.
			lastSubmittedIndex = submitIndex;
		}
		if (presentWorkerAwaitsSubmit || !submitted || submitFailed) {
			Thread p = presentWorker;
			if (p != null) {
				LockSupport.unpark(p);
			}
		}
	}

	/**
	 * Lane 1 only: the present waits on a binary semaphore that submit {@code required} signals,
	 * and that signal must already be queued (VUID-vkQueuePresentKHR-pWaitSemaphores-03268).
	 * Returns false if lane 0 failed or died, in which case the present is skipped.
	 */
	private static boolean awaitSubmitIssued(long required) {
		if (submitFailed || asyncError != null) {
			return false;
		}
		if (lastSubmittedIndex >= required) {
			return true;
		}
		long start = System.nanoTime();
		int spins = 0;
		try {
			while (lastSubmittedIndex < required) {
				if (submitFailed || asyncError != null) {
					return false;
				}
				if ((++spins & 31) == 0 && System.nanoTime() - start >= WORKER_SPIN_NS) {
					presentWorkerAwaitsSubmit = true;
					if (submitFailed || asyncError != null) {
						return false;
					}
					if (lastSubmittedIndex >= required) {
						break;
					}
					Thread w = worker;
					if (w == null || !w.isAlive()) {
						return !submitFailed && asyncError == null && lastSubmittedIndex >= required;
					}
					LockSupport.parkNanos(VulkanAsyncPresenter.class, PARK_NS);
				} else {
					Thread.onSpinWait();
				}
			}
			return !submitFailed && asyncError == null;
		} finally {
			presentWorkerAwaitsSubmit = false;
		}
	}

	private static void recordPresentStatus(int result) {
		while (result != VK12.VK_SUCCESS) {
			int prev = latestPresentResult;
			// Keep the first hard error; a suboptimal report never hides one.
			if (prev != VK12.VK_SUCCESS && prev != KHRSwapchain.VK_SUBOPTIMAL_KHR) {
				return;
			}
			if (PRESENT_RESULT.compareAndSet(prev, result)) {
				return;
			}
		}
	}

	private static boolean usable(int result) {
		return result == VK12.VK_SUCCESS || result == KHRSwapchain.VK_SUBOPTIMAL_KHR;
	}

	private static void runPresent(Jobs jobs, int i, boolean presentLane) {
		VkDevice device = jobs.device[i];
		VkQueue queue = jobs.queue[i];
		jobs.device[i] = null;
		jobs.queue[i] = null;
		long acquireSem = jobs.acquireSem[i];
		long preWaitNs = 0L;
		long presNs = 0L;
		long presCyc = 0L;
		long acqNs = 0L;
		long acqCyc = 0L;
		try {
			int presRes;
			long preWaitStart = VulkanDiagTracker.ENABLED && presentLane ? System.nanoTime() : 0L;
			long reqSubmit = jobs.requiredSubmit[i];
			boolean submitReady = !submitFailed && asyncError == null
				&& (presentLane
					? awaitSubmitIssued(reqSubmit)
					: (reqSubmit == Long.MIN_VALUE || lastSubmittedIndex >= reqSubmit));
			if (preWaitStart != 0L) {
				preWaitNs = System.nanoTime() - preWaitStart;
			}
			if (!submitReady) {
				presRes = VK12.VK_ERROR_DEVICE_LOST;
			} else {
				long t0 = System.nanoTime();
				long c0 = VulkanDiagTracker.ENABLED ? Win32DisplayRuntime.currentThreadCycles() : 0L;
				jobs.activePresentMode = jobs.presentMode[i];
				presRes = backend.present(jobs, queue, jobs.swapchain[i], jobs.presentSem[i], jobs.imageIndex[i], jobs.presentId[i]);
				presNs = System.nanoTime() - t0;
				if (VulkanDiagTracker.ENABLED) {
					presCyc = Math.max(0L, Win32DisplayRuntime.currentThreadCycles() - c0);
				}
			}
			outPresentNs = presNs;
			recordPresentStatus(presRes);
			int acqRes = 0;
			if (acquireSem != 0L) {
				if (usable(presRes)) {
					long t1 = System.nanoTime();
					long c1 = VulkanDiagTracker.ENABLED ? Win32DisplayRuntime.currentThreadCycles() : 0L;
					long packed = backend.acquire(jobs, device, jobs.swapchain[i], acquireSem);
					acqNs = System.nanoTime() - t1;
					acqRes = (int) (packed >> 32);
					if (VulkanDiagTracker.ENABLED) {
						acqCyc = Math.max(0L, Win32DisplayRuntime.currentThreadCycles() - c1);
					}
					ACQUIRES.publish(true, acqRes, (int) packed);
				} else {
					acqRes = presRes;
					ACQUIRES.publish(false, presRes, -1);
				}
				outAcquireNs = acqNs;
			}
			if ((presNs >= SLOW_WSI_CALL_NS || acqNs >= SLOW_WSI_CALL_NS) && shouldLogSlowWsi(System.nanoTime())) {
				LOGGER.warn("Slow Vulkan WSI worker op: present={} ms (res={}), acquire={} ms (res={}, sem={}, dual={}, acqOut={})",
					String.format(java.util.Locale.ROOT, "%.1f", presNs / 1e6), presRes,
					String.format(java.util.Locale.ROOT, "%.1f", acqNs / 1e6), acqRes,
					acquireSem != 0L, presentLane, ACQUIRES.outstanding());
			}
		} catch (Throwable t) {
			LOGGER.error("Unexpected failure in VulkanAsyncPresenter", t);
			recordPresentStatus(VK12.VK_ERROR_DEVICE_LOST);
			if (acquireSem != 0L) {
				ACQUIRES.publish(false, VK12.VK_ERROR_DEVICE_LOST, -1);
			}
		}
		if (VulkanDiagTracker.ENABLED) {
			VulkanDiagTracker.recordWorkerPresentAcquire(preWaitNs, presNs, presCyc, acqNs, acqCyc, Win32DisplayRuntime.currentProcessorNumber());
		}
		presentDoneSeq = presentDoneSeq + 1L;
	}

	private static void runAcquire(Jobs jobs, int i) {
		VkDevice device = jobs.device[i];
		jobs.device[i] = null;
		try {
			int prevPres = latestPresentResult;
			if (!submitFailed && asyncError == null && usable(prevPres)) {
				long t0 = System.nanoTime();
				long packed = backend.acquire(jobs, device, jobs.swapchain[i], jobs.acquireSem[i]);
				long acqNs = System.nanoTime() - t0;
				int acqRes = (int) (packed >> 32);
				if (acqNs >= SLOW_WSI_CALL_NS && shouldLogSlowWsi(System.nanoTime())) {
					LOGGER.warn("Slow Vulkan WSI pre-acquire: acquire={} ms (res={}, acqOut={})",
						String.format(java.util.Locale.ROOT, "%.1f", acqNs / 1e6), acqRes, ACQUIRES.outstanding());
				}
				ACQUIRES.publish(true, acqRes, (int) packed);
			} else {
				ACQUIRES.publish(false, (submitFailed || asyncError != null) ? VK12.VK_ERROR_DEVICE_LOST : prevPres, -1);
			}
		} catch (Throwable t) {
			LOGGER.error("Unexpected failure in VulkanAsyncPresenter pre-acquire", t);
			ACQUIRES.publish(false, VK12.VK_ERROR_DEVICE_LOST, -1);
		}
	}

	private static long presentBlock(Jobs lane) {
		long block = lane.presentBlock;
		if (block == 0L) {
			block = MemoryUtil.nmemCalloc(1, PRESENT_BLOCK_SIZE);
			if (block == 0L) {
				throw new OutOfMemoryError("VulkanAsyncPresenter present block");
			}
			MemoryUtil.memPutInt(block + VkPresentInfoKHR.STYPE, KHRSwapchain.VK_STRUCTURE_TYPE_PRESENT_INFO_KHR);
			MemoryUtil.memPutInt(block + VkPresentInfoKHR.WAITSEMAPHORECOUNT, 1);
			MemoryUtil.memPutAddress(block + VkPresentInfoKHR.PWAITSEMAPHORES, block + PRESENT_SEM_OFFSET);
			MemoryUtil.memPutInt(block + VkPresentInfoKHR.SWAPCHAINCOUNT, 1);
			MemoryUtil.memPutAddress(block + VkPresentInfoKHR.PSWAPCHAINS, block + PRESENT_SWAPCHAIN_OFFSET);
			MemoryUtil.memPutAddress(block + VkPresentInfoKHR.PIMAGEINDICES, block + PRESENT_INDEX_OFFSET);
			long ids = block + PRESENT_ID_STRUCT_OFFSET;
			MemoryUtil.memPutInt(ids + VkPresentIdKHR.STYPE, KHRPresentId.VK_STRUCTURE_TYPE_PRESENT_ID_KHR);
			MemoryUtil.memPutInt(ids + VkPresentIdKHR.SWAPCHAINCOUNT, 1);
			MemoryUtil.memPutAddress(ids + VkPresentIdKHR.PPRESENTIDS, block + PRESENT_ID_VALUE_OFFSET);
			VkSwapchainPresentModeInfoKHR.create(block + PRESENT_MODE_OFFSET).sType$Default()
				.pPresentModes(MemoryUtil.memIntBuffer(block + PRESENT_MODE_VALUE_OFFSET, 1));
			lane.presentBlock = block;
		}
		return block;
	}

	static long pack(int result, int imageIndex) {
		return ((long) result << 32) | (imageIndex & 0xFFFFFFFFL);
	}

	/** Tests: replaces queue calls and worker thread setup. Pass nulls to restore the native ones. */
	static void useTestHooks(Backend testBackend, Runnable testWorkerSetup) {
		backend = testBackend != null ? testBackend : NATIVE;
		workerSetup = testWorkerSetup != null ? testWorkerSetup : VulkanAsyncPresenter::setUpNativeWorker;
		beforeWorkerStart = testBackend != null ? () -> {} : Win32DisplayRuntime::noteRenderThreadProcessor;
	}

	/** Tests: ends both worker threads; the next job starts new ones. Lanes must be idle. */
	static void stopWorkersForTest() throws InterruptedException {
		stopWorkers = true;
		try {
			for (Thread t : new Thread[]{worker, presentWorker}) {
				if (t != null) {
					LockSupport.unpark(t);
					t.join(2000L);
				}
			}
		} finally {
			worker = null;
			presentWorker = null;
			workerParked = false;
			presentWorkerParked = false;
			stopWorkers = false;
		}
	}

	/** Tests: forgets all render-side state. Both lanes must be idle. */
	static void resetForTest() {
		if (!idle()) {
			throw new IllegalStateException("Lanes are busy");
		}
		setSurfaceActive(false, false);
		waitedSinceHarvest = false;
		ACQUIRES.reset();
		latestPresentResult = VK12.VK_SUCCESS;
		presentEnqueuedSeq = presentDoneSeq;
		dualQueue = null;
		asyncError = null;
		longWaitStreak = 0;
		workerWaitWarnNs = DEFAULT_WORKER_WAIT_WARN_NS;
		workerWaitTimeoutNs = DEFAULT_WORKER_WAIT_TIMEOUT_NS;
		hungTeardownTimeoutNs = DEFAULT_HUNG_TEARDOWN_TIMEOUT_NS;
		workerTimedOut = false;
		gpuDrainTimedOut = false;
		LAST_SLOW_WSI_WARN_NS.set(0L);
		resetSubmittedIndex();
	}
}
