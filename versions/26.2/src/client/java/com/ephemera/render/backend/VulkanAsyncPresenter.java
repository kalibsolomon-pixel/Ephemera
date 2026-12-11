package com.ephemera.render.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.CaptureOptimizationService;
import com.mojang.blaze3d.vulkan.VulkanQueue;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRPresentId;
import org.lwjgl.vulkan.KHRSwapchain;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPresentIdKHR;
import org.lwjgl.vulkan.VkPresentInfoKHR;
import org.lwjgl.vulkan.VkQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dedicated single-thread asynchronous Vulkan queue submitter, swapchain presenter and
 * pre-acquirer.
 *
 * <p>On Windows DWM / WDDM, {@code vkQueueSubmit2KHR} (~70-130 us) and {@code vkQueuePresentKHR}
 * (~250 us) block the calling CPU thread inside kernel transitions while the render thread has
 * next-frame CPU work ready. Both are handed, in exact program order, to one FIFO worker thread
 * ({@code Ephemera-VkPresent}) through a lock-free single-producer / single-consumer job ring:
 * <ul>
 *   <li>{@code JOB_SUBMIT}: {@code VulkanQueue.Submission.close()} ({@code vkQueueSubmit2KHR}).</li>
 *   <li>{@code JOB_PRESENT_AND_ACQUIRE}: {@code vkQueuePresentKHR} + optional next-frame
 *       {@code vkAcquireNextImageKHR}.</li>
 * </ul>
 *
 * <p>Vulkan external synchronization is preserved because only the worker touches
 * {@code VkQueue} / {@code VkSwapchainKHR} while jobs are queued; the render thread drains the
 * ring ({@link #awaitIdle()}) before any direct queue/swapchain use. {@code head} advances only
 * after a job has fully finished, so {@code head == tail} is exactly "worker idle".
 */
public final class VulkanAsyncPresenter {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/VulkanPresent");
	private static final boolean DISABLED = Boolean.getBoolean("ephemera.vulkan.syncPresent");
	private static final boolean SYNC_SUBMIT = Boolean.getBoolean("ephemera.vulkan.syncSubmit");

	private static final int RING_CAP = 8;
	private static final int RING_MASK = RING_CAP - 1;

	private static final int JOB_SUBMIT = 1;
	private static final int JOB_PRESENT_AND_ACQUIRE = 2;

	private static final int COND_IDLE = 0;
	private static final int COND_SUBMITTED = 1;
	private static final int COND_PRESENT_DONE = 2;
	private static final int COND_RING_SPACE = 3;

	/** Base spin floor before parking so sub-80 us waits never pay OS wakeup jitter. */
	private static final long SPIN_NS = 80_000L;
	/** Adaptive spin ceiling for COND_PRESENT_DONE on >4-core uncapped desktops (avoids WDDM park/unpark jitter). */
	private static final long PRESENT_SPIN_MAX_NS = 250_000L;
	/** Shorter spin window while recording/streaming so CPU time yields cleanly to encoders without OS park jitter. */
	private static final long CAPTURE_SPIN_NS = 50_000L;
	/** Safety-net park bound; every job completion unparks the waiter explicitly. */
	private static final long PARK_NS = 1_000_000L;
	private static final boolean LOW_CORE_CPU = Runtime.getRuntime().availableProcessors() <= 4;
	/** Render-thread-only EMA of observed COND_PRESENT_DONE wait duration (nanoseconds). */
	private static long emaPresentWaitNs = SPIN_NS;

	/** Consumer index: advanced only after the job at {@code head & RING_MASK} has completed. */
	private static volatile long head = 0L;
	/** Producer index: advanced after the slot at {@code tail & RING_MASK} is fully written. */
	private static volatile long tail = 0L;
	private static volatile Thread worker;
	private static volatile Thread renderWaiter;
	private static volatile boolean workerParked;
	/** Monotonic deadline until which the worker stays warm (spinning) for an imminent Stage 2 present. */
	private static volatile long spinHoldUntilNs;
	/** Hard upper bound on a pre-wake spin hold so a stalled render thread can never pin a core. */
	static final long MAX_SPIN_HOLD_NS = 5_000_000L;

	private static volatile long lastSubmittedIndex = Long.MIN_VALUE;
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
	private static volatile boolean uncappedPresent;
	private static volatile boolean surfaceReady;
	private static volatile boolean presentAcquirePending;
	private static volatile boolean presentAcquireDone;

	// Ring slots (published by the volatile tail write, released by the volatile head write)
	private static final int[] slotType = new int[RING_CAP];
	private static final VulkanQueue.Submission[] slotSubmission = new VulkanQueue.Submission[RING_CAP];
	private static final long[] slotSubmitIndex = new long[RING_CAP];
	private static final VkDevice[] slotDevice = new VkDevice[RING_CAP];
	private static final VkQueue[] slotQueue = new VkQueue[RING_CAP];
	private static final long[] slotSwapchain = new long[RING_CAP];
	private static final long[] slotPresentSem = new long[RING_CAP];
	private static final int[] slotImageIndex = new int[RING_CAP];
	private static final boolean[] slotPreAcquire = new boolean[RING_CAP];
	private static final long[] slotAcquireSem = new long[RING_CAP];
	private static final long[] slotPresentId = new long[RING_CAP];

	// Worker-owned persistent native block: VkPresentInfoKHR + pWaitSemaphores + pSwapchains + pImageIndices
	// + acquire out index + VkPresentIdKHR and its id (chained only for NVIDIA Reflex frames)
	private static final int PRESENT_SEM_OFFSET = VkPresentInfoKHR.SIZEOF;
	private static final int PRESENT_SWAPCHAIN_OFFSET = PRESENT_SEM_OFFSET + 8;
	private static final int PRESENT_INDEX_OFFSET = PRESENT_SWAPCHAIN_OFFSET + 8;
	private static final int ACQUIRE_INDEX_OFFSET = PRESENT_INDEX_OFFSET + 4;
	private static final int PRESENT_ID_STRUCT_OFFSET = (ACQUIRE_INDEX_OFFSET + 4 + 7) & ~7;
	private static final int PRESENT_ID_VALUE_OFFSET = (PRESENT_ID_STRUCT_OFFSET + VkPresentIdKHR.SIZEOF + 7) & ~7;
	private static final int PRESENT_BLOCK_SIZE = PRESENT_ID_VALUE_OFFSET + 8;
	private static long presentBlock;

	// Job outputs (published before presentAcquireDone = true / head advance)
	private static int outPresentResult;
	private static boolean outAcquired;
	private static int outAcquireResult;
	private static int outAcquiredImageIndex;
	private static long outPresentNs;
	private static long outAcquireNs;

	private VulkanAsyncPresenter() {}

	/** Capability check: modern sync is active and async present has not been disabled via property. */
	public static boolean isEnabled() {
		return !DISABLED && VulkanModernCapabilities.modernSyncActive();
	}

	/** Active runtime state: true only when an uncapped (IMMEDIATE/MAILBOX) swapchain is ready. */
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
		uncappedPresent = uncapped;
		surfaceReady = ready;
	}

	private static Thread ensureWorker() {
		Thread t = worker;
		if (t != null && t.isAlive()) {
			return t;
		}
		synchronized (VulkanAsyncPresenter.class) {
			t = worker;
			if (t != null && t.isAlive()) {
				return t;
			}
			t = new Thread(VulkanAsyncPresenter::runLoop, "Ephemera-VkPresent");
			t.setDaemon(true);
			t.setPriority(Thread.MAX_PRIORITY);
			t.start();
			worker = t;
			return t;
		}
	}

	/**
	 * Queues {@code submission.close()} ({@code vkQueueSubmit2KHR}) behind all earlier jobs.
	 * Render thread only. The submission must not be touched again by the caller.
	 */
	public static void enqueueSubmit(VulkanQueue.Submission submission, long submitIndex) {
		checkAsyncError();
		long t = tail;
		if (t - head >= RING_CAP) {
			awaitCondition(COND_RING_SPACE, 0L);
		}
		int i = (int) (t & RING_MASK);
		slotType[i] = JOB_SUBMIT;
		slotSubmission[i] = submission;
		slotSubmitIndex[i] = submitIndex;
		tail = t + 1;
		Thread w = ensureWorker();
		if (workerParked) {
			LockSupport.unpark(w);
		}
	}

	/**
	 * Queues {@code vkQueuePresentKHR} (and optionally {@code vkAcquireNextImageKHR} for the next
	 * frame) behind all earlier jobs. Render thread only; the caller must not touch
	 * {@code presentQueue} or {@code swapchain} until {@link #harvest()} / {@link #awaitIdle()}.
	 */
	public static void dispatch(VkDevice device, VkQueue presentQueue, long swapchain,
								long presentSemaphore, int presentImageIndex,
								boolean preAcquire, long nextAcquireSemaphore, long presentId) {
		checkAsyncError();
		if (presentAcquirePending) {
			// Unharvested earlier present: let it finish so its done flag cannot be mistaken for this job's.
			awaitCondition(COND_PRESENT_DONE, 0L);
		}
		presentAcquirePending = true;
		presentAcquireDone = false;
		long t = tail;
		if (t - head >= RING_CAP) {
			awaitCondition(COND_RING_SPACE, 0L);
		}
		int i = (int) (t & RING_MASK);
		slotType[i] = JOB_PRESENT_AND_ACQUIRE;
		slotDevice[i] = device;
		slotQueue[i] = presentQueue;
		slotSwapchain[i] = swapchain;
		slotPresentSem[i] = presentSemaphore;
		slotImageIndex[i] = presentImageIndex;
		slotPreAcquire[i] = preAcquire;
		slotAcquireSem[i] = nextAcquireSemaphore;
		slotPresentId[i] = presentId;
		refreshArrivalRecording();
		tail = t + 1;
		Thread w = ensureWorker();
		if (workerParked) {
			LockSupport.unpark(w);
		}
	}

	/** Records a direct render-thread {@code vkQueueSubmit2KHR} completion timestamp for Reflex anchoring. */
	public static void recordDirectSubmitArrival(long submitIndex, long nowNs) {
		int s = (int) (submitIndex & 3L);
		directArriveId[s] = submitIndex;
		directArriveNs[s] = nowNs;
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
		lastSubmittedIndex = Long.MIN_VALUE;
		Arrays.fill(directArriveId, -1L);
		Arrays.fill(workerArriveId, -1L);
	}

	/** True once {@code vkQueueSubmit2KHR} has been issued for {@code submitIndex} (or nothing is queued). */
	public static boolean isSubmitted(long submitIndex) {
		return lastSubmittedIndex >= submitIndex || head == tail;
	}

	/** Waits until {@code vkQueueSubmit2KHR} has been issued for {@code targetSubmitIndex}. */
	public static void awaitSubmitted(long targetSubmitIndex) {
		if (!isSubmitted(targetSubmitIndex)) {
			awaitCondition(COND_SUBMITTED, targetSubmitIndex);
		}
		checkAsyncError();
	}

	/** Waits until every queued job has finished touching {@code VkQueue} / {@code VkSwapchainKHR}. */
	public static void awaitIdle() {
		if (head != tail) {
			awaitCondition(COND_IDLE, 0L);
		}
		checkAsyncError();
	}

	/** Drains all jobs and discards any unconsumed pre-acquired result (on resize/destroy). */
	public static void awaitAndReset() {
		try {
			awaitIdle();
		} finally {
			presentAcquirePending = false;
			presentAcquireDone = false;
			outAcquired = false;
		}
	}

	public static boolean hasResult() {
		return presentAcquirePending;
	}

	/**
	 * Waits for any pending async present + pre-acquire job to complete without consuming its
	 * outputs, so a later {@link #harvest()} inside {@code blitFromTexture} returns immediately
	 * with zero post-input stall (used by Ultra 1-frame-in-flight low-latency mode).
	 */
	public static boolean awaitPresentDone() {
		if (!presentAcquirePending || presentAcquireDone || head == tail) {
			return false;
		}
		awaitCondition(COND_PRESENT_DONE, 0L);
		checkAsyncError();
		return true;
	}

	/**
	 * Waits only for the pending present + pre-acquire job (not for later queued submits);
	 * outputs remain readable by the render thread afterwards.
	 */
	public static void harvest() {
		if (!presentAcquireDone && head != tail) {
			awaitCondition(COND_PRESENT_DONE, 0L);
		} else if (!LOW_CORE_CPU && emaPresentWaitNs > SPIN_NS) {
			// Present already completed in background: decay adaptive spin budget back toward SPIN_NS.
			emaPresentWaitNs = Math.max(SPIN_NS, (emaPresentWaitNs * 7L) >>> 3);
		}
		presentAcquirePending = false;
		presentAcquireDone = false;
		checkAsyncError();
	}

	public static int presentResult() { return outPresentResult; }
	public static boolean acquired() { return outAcquired; }
	public static int acquireResult() { return outAcquireResult; }
	public static int acquiredImageIndex() { return outAcquiredImageIndex; }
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
	private static void refreshArrivalRecording() {
		EphemeraConfig.VulkanLowLatencyMode mode = EphemeraCommon.config().backendVulkanLowLatency;
		boolean need = mode == EphemeraConfig.VulkanLowLatencyMode.REFLEX
			|| mode == EphemeraConfig.VulkanLowLatencyMode.ULTRA;
		if (need && VulkanNativeLowLatency.available()) {
			need = false;
		}
		recordSubmitArrivals = need;
	}

	private static boolean conditionMet(int cond, long arg) {
		return switch (cond) {
			case COND_SUBMITTED -> lastSubmittedIndex >= arg || head == tail;
			case COND_PRESENT_DONE -> presentAcquireDone || head == tail;
			case COND_RING_SPACE -> tail - head < RING_CAP;
			default -> head == tail;
		};
	}

	/**
	 * Spin-then-park wait. {@code renderWaiter} is published before the condition is rechecked,
	 * and the worker reads it after its volatile state writes, so a wakeup can never be lost.
	 */
	private static void awaitCondition(int cond, long arg) {
		if (conditionMet(cond, arg)) {
			if (cond == COND_PRESENT_DONE && !LOW_CORE_CPU && emaPresentWaitNs > SPIN_NS) {
				emaPresentWaitNs = Math.max(SPIN_NS, (emaPresentWaitNs * 7L) >>> 3);
			}
			return;
		}
		renderWaiter = Thread.currentThread();
		try {
			long start = System.nanoTime();
			long spinBudget;
			if (CaptureOptimizationService.isCaptureActive()) {
				spinBudget = CAPTURE_SPIN_NS;
			} else if (cond == COND_PRESENT_DONE && !LOW_CORE_CPU && uncappedPresent) {
				long target = (emaPresentWaitNs * 5L) >>> 2;
				spinBudget = Math.max(SPIN_NS, Math.min(PRESENT_SPIN_MAX_NS, target));
			} else {
				spinBudget = SPIN_NS;
			}
			int spins = 0;
			boolean park = false;
			while (!conditionMet(cond, arg)) {
				if (park) {
					Thread w = worker;
					if (w == null || !w.isAlive()) {
						// Crash instead of freezing the render thread forever on a dead worker.
						throw new IllegalStateException("Ephemera Vulkan submit worker is not running", asyncError);
					}
					LockSupport.parkNanos(VulkanAsyncPresenter.class, PARK_NS);
				} else {
					Thread.onSpinWait();
					if ((++spins & 31) == 0 && System.nanoTime() - start >= spinBudget) {
						park = true;
					}
				}
			}
			if (cond == COND_PRESENT_DONE && !LOW_CORE_CPU) {
				long waited = System.nanoTime() - start;
				if (waited > 0L && waited < 2_000_000L) {
					long nextEma = (emaPresentWaitNs * 7L + waited) >>> 3;
					emaPresentWaitNs = Math.max(SPIN_NS, Math.min(PRESENT_SPIN_MAX_NS, nextEma));
				}
			}
		} finally {
			renderWaiter = null;
		}
	}

	/**
	 * Pre-wakes an already-running async present worker immediately before the Stage 2 spin tail
	 * so {@code dispatch()} does not pay an OS thread-unpark delay right after precision pacing.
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

	private static void runLoop() {
		Win32DisplayRuntime.boostCurrentThreadHighQoS();
		boolean capturePrio = false;
		while (true) {
			boolean wantCapturePrio = CaptureOptimizationService.isCaptureActive();
			if (wantCapturePrio != capturePrio) {
				capturePrio = wantCapturePrio;
				try {
					Thread.currentThread().setPriority(capturePrio ? Thread.NORM_PRIORITY + 1 : Thread.MAX_PRIORITY);
				} catch (SecurityException ignored) {
				}
			}
			long h = head;
			if (h == tail) {
				long spinStart = System.nanoTime();
				long workerSpin = capturePrio ? CAPTURE_WORKER_SPIN_NS : WORKER_SPIN_NS;
				int spins = 0;
				while (h == tail) {
					Thread.onSpinWait();
					if ((++spins & 31) == 0 && shouldParkWorker(System.nanoTime(), spinStart, workerSpin, spinHoldUntilNs)) {
						workerParked = true;
						if (head == tail && shouldParkWorker(System.nanoTime(), spinStart, workerSpin, spinHoldUntilNs)) {
							LockSupport.park(VulkanAsyncPresenter.class);
						}
						workerParked = false;
						break;
					}
				}
				continue;
			}
			int i = (int) (h & RING_MASK);
			if (slotType[i] == JOB_SUBMIT) {
				runSubmit(i);
			} else {
				runPresentAndAcquire(i);
			}
			head = h + 1;
			Thread waiter = renderWaiter;
			if (waiter != null) {
				LockSupport.unpark(waiter);
			}
		}
	}

	private static void runSubmit(int i) {
		VulkanQueue.Submission submission = slotSubmission[i];
		long submitIndex = slotSubmitIndex[i];
		slotSubmission[i] = null;
		long t0 = VulkanDiagTracker.ENABLED ? System.nanoTime() : 0L;
		try {
			submission.close();
		} catch (Throwable t) {
			LOGGER.error("Async vkQueueSubmit2KHR failed for submit index {}", submitIndex, t);
			if (asyncError == null) {
				asyncError = t;
			}
		}
		if (VulkanDiagTracker.ENABLED) {
			VulkanDiagTracker.recordWorkerSubmit(System.nanoTime() - t0);
		}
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
		lastSubmittedIndex = submitIndex;
	}

	private static void runPresentAndAcquire(int i) {
		VkDevice device = slotDevice[i];
		VkQueue queue = slotQueue[i];
		slotDevice[i] = null;
		slotQueue[i] = null;
		try {
			executePresentAndAcquire(device, queue, slotSwapchain[i], slotPresentSem[i], slotImageIndex[i],
				slotPreAcquire[i], slotAcquireSem[i], slotPresentId[i]);
		} catch (Throwable t) {
			LOGGER.error("Unexpected failure in VulkanAsyncPresenter", t);
			outPresentResult = VK12.VK_ERROR_DEVICE_LOST;
			outAcquired = false;
			outAcquireResult = VK12.VK_ERROR_DEVICE_LOST;
			outAcquiredImageIndex = -1;
		}
		if (VulkanDiagTracker.ENABLED) {
			VulkanDiagTracker.recordWorkerPresentAcquire(outPresentNs, outAcquireNs);
		}
		presentAcquireDone = true;
	}

	private static void executePresentAndAcquire(VkDevice device, VkQueue queue, long swapchain, long presentSem,
												 int imageIndex, boolean preAcquire, long acquireSem, long presentId) {
		long block = presentBlock;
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
			presentBlock = block;
		}
		MemoryUtil.memPutLong(block + PRESENT_SEM_OFFSET, presentSem);
		MemoryUtil.memPutLong(block + PRESENT_SWAPCHAIN_OFFSET, swapchain);
		MemoryUtil.memPutInt(block + PRESENT_INDEX_OFFSET, imageIndex);
		MemoryUtil.memPutLong(block + PRESENT_ID_VALUE_OFFSET, presentId);
		MemoryUtil.memPutAddress(block + VkPresentInfoKHR.PNEXT, presentId != 0L ? block + PRESENT_ID_STRUCT_OFFSET : 0L);

		long t0 = VulkanDiagTracker.ENABLED ? System.nanoTime() : 0L;
		VulkanNativeLowLatency.markPresent(presentId, true);
		int presRes = KHRSwapchain.nvkQueuePresentKHR(queue, block);
		VulkanNativeLowLatency.markPresent(presentId, false);
		long t1 = VulkanDiagTracker.ENABLED ? System.nanoTime() : 0L;
		outPresentResult = presRes;
		outPresentNs = t1 - t0;

		if (preAcquire && (presRes == VK12.VK_SUCCESS || presRes == KHRSwapchain.VK_SUBOPTIMAL_KHR)) {
			long pIndex = block + ACQUIRE_INDEX_OFFSET;
			MemoryUtil.memPutInt(pIndex, -1);
			int acqRes = KHRSwapchain.nvkAcquireNextImageKHR(device, swapchain, 5_000_000_000L, acquireSem, 0L, pIndex);
			long t2 = VulkanDiagTracker.ENABLED ? System.nanoTime() : 0L;
			outAcquired = true;
			outAcquireResult = acqRes;
			outAcquiredImageIndex = MemoryUtil.memGetInt(pIndex);
			outAcquireNs = t2 - t1;
		} else {
			outAcquired = false;
			outAcquireResult = VK12.VK_SUCCESS;
			outAcquiredImageIndex = -1;
			outAcquireNs = 0L;
		}
	}
}
