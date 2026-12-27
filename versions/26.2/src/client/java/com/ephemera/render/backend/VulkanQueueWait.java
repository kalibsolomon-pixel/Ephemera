package com.ephemera.render.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.render.AcquireSemaphorePool;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSemaphoreSubmitInfo;
import org.lwjgl.vulkan.VkSubmitInfo2;

/**
 * Bounded, result-checked Vulkan queue synchronization helper with independent deferred fence
 * retirement.
 *
 * <p>Replaces unbounded {@code vkQueueWaitIdle} calls (whose {@code VkResult} vanilla discards)
 * with temporary {@code VkFence} waits sliced in 50 ms increments with OS sleep-jump forgiveness.
 * Unused fences on submission failure are destroyed immediately; timed-out or errored fences are
 * NEVER destroyed while potentially in flight and are instead tracked independently of DXGI's
 * retired imports so they can be reaped cleanly once {@code vkGetFenceStatus} reports
 * {@code VK_SUCCESS}.
 */
public final class VulkanQueueWait {
	public enum Result {
		OK,
		TIMEOUT,
		BUDGET_EXHAUSTED,
		INVALID_STATE,
		FENCE_CREATE_FAILED,
		SUBMIT_FAILED,
		ERROR;

		/** True iff {@code vkQueueSubmit*} accepted the batch onto the GPU queue. */
		public boolean wasSubmitted() {
			return this == OK || this == TIMEOUT || this == ERROR;
		}
	}

	/**
	 * Per-surface retry buffer for signaled binary acquire semaphores that must be waited on before
	 * {@link AcquireSemaphorePool#idle()} can mark them reusable. Preserves unsubmitted semaphore
	 * indices across pre-submit failures ({@link Result#FENCE_CREATE_FAILED},
	 * {@link Result#SUBMIT_FAILED}, or worker timeout) so subsequent swapchain recreation retries
	 * the exact semaphore wait instead of prematurely idling still-signaled binary semaphores.
	 */
	public static final class AcquireDrainBuffer {
		private int[] indices = new int[8];
		private int count;

		public void record(int semaphoreIndex) {
			if (semaphoreIndex < 0) {
				return;
			}
			for (int i = 0; i < count; i++) {
				if (indices[i] == semaphoreIndex) {
					return;
				}
			}
			if (count == indices.length) {
				indices = Arrays.copyOf(indices, indices.length * 2);
			}
			indices[count++] = semaphoreIndex;
		}

		public int pendingCount() {
			return count;
		}

		public boolean canIdlePool() {
			return count == 0 && !VulkanQueueWait.hasPendingFences();
		}

		/**
		 * Attempts to unsignal every recorded binary acquire semaphore on {@code queue} within
		 * {@code timeoutNs}. Clears recorded indices ONLY once the wait batch has actually been
		 * accepted by the GPU queue, and calls {@code pool.idle()} ONLY once both this drain and
		 * any previously timed-out fences have confirmed completion.
		 *
		 * @return number of semaphores drained ({@code >= 0}), or {@code -1} on failure/timeout
		 */
		public int drain(VkDevice dev, VkQueue queue, long[] acquireSemaphores, long timeoutNs, AcquireSemaphorePool pool) {
			VulkanQueueWait.reapPendingFences();
			int n = count;
			if (n > 0) {
				if (VulkanAsyncPresenter.isWorkerTimedOut()) {
					return -1;
				}
				Result res;
				try (MemoryStack stack = MemoryStack.stackPush()) {
					VkSemaphoreSubmitInfo.Buffer wait = VkSemaphoreSubmitInfo.calloc(n, stack);
					for (int i = 0; i < n; i++) {
						wait.get(i).sType$Default().semaphore(acquireSemaphores[indices[i]])
							.stageMask(KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
					}
					VkSubmitInfo2.Buffer submit = VkSubmitInfo2.calloc(1, stack)
						.sType$Default().pWaitSemaphoreInfos(wait);
					res = VulkanQueueWait.waitQueueBounded(dev, queue, submit, timeoutNs, "Vulkan acquire semaphore drain");
				}
				if (res.wasSubmitted()) {
					count = 0;
				}
				if (res != Result.OK) {
					return -1;
				}
				if (canIdlePool()) {
					pool.idle();
				}
				return n;
			}
			if (VulkanQueueWait.hasPendingFences()) {
				if (!VulkanQueueWait.awaitPendingFences(timeoutNs)) {
					return -1;
				}
				if (canIdlePool()) {
					pool.idle();
				}
			}
			return 0;
		}
	}

	/** Default live-frame acquire-semaphore drain timeout (1.5 s). */
	public static final long LIVE_DRAIN_WAIT_NS = Math.max(250L, Math.min(10_000L,
		Long.getLong("ephemera.vulkan.liveDrainTimeoutMs", 1_500L))) * 1_000_000L;
	/** Default swapchain teardown / queue-idle timeout (10 s) so transient 2-3 s GPU stalls recover cleanly. */
	public static final long TEARDOWN_WAIT_NS = Math.max(1_000L, Math.min(30_000L,
		Long.getLong("ephemera.vulkan.queueWaitTimeoutMs", 10_000L))) * 1_000_000L;
	/** Default resize / DXGI teardown graphics-queue idle timeout (5 s). */
	public static final long RESIZE_WAIT_NS = Math.max(500L, Math.min(20_000L,
		Long.getLong("ephemera.vulkan.resizeWaitTimeoutMs", 5_000L))) * 1_000_000L;

	private static final long SLICE_NS = 50_000_000L;
	private static final long SLEEP_JUMP_THRESHOLD_NS = 1_000_000_000L;
	private static final int MAX_CLOCK_JUMPS = 2;
	private static final int MAX_PENDING_FENCES = 64;

	interface Ops {
		long createFence(VkDevice dev);
		int submit(VkQueue queue, VkSubmitInfo2.Buffer submitOrNull, long fence);
		int waitFence(VkDevice dev, long fence, long timeoutNs);
		int getFenceStatus(VkDevice dev, long fence);
		void destroyFence(VkDevice dev, long fence);
		long nanoTime();
	}

	private static final Ops NATIVE = new Ops() {
		@Override
		public long createFence(VkDevice dev) {
			try (MemoryStack stack = MemoryStack.stackPush()) {
				VkFenceCreateInfo info = VkFenceCreateInfo.calloc(stack).sType$Default();
				LongBuffer pFence = stack.mallocLong(1);
				int res = VK10.vkCreateFence(dev, info, null, pFence);
				if (res == VK10.VK_ERROR_DEVICE_LOST) VulkanDxgiAsyncPresenter.observeResult(dev, res, "fence creation");
				return res == VK10.VK_SUCCESS ? pFence.get(0) : 0L;
			}
		}

		@Override
		public int submit(VkQueue queue, VkSubmitInfo2.Buffer submitOrNull, long fence) {
			if (submitOrNull == null) {
				// Empty queue-idle fence submission works on every Vulkan 1.0+ queue family.
				return VK10.nvkQueueSubmit(queue, 0, 0L, fence);
			}
			return KHRSynchronization2.vkQueueSubmit2KHR(queue, submitOrNull, fence);
		}

		@Override
		public int waitFence(VkDevice dev, long fence, long timeoutNs) {
			return VK10.vkWaitForFences(dev, fence, true, timeoutNs);
		}

		@Override
		public int getFenceStatus(VkDevice dev, long fence) {
			return VK10.vkGetFenceStatus(dev, fence);
		}

		@Override
		public void destroyFence(VkDevice dev, long fence) {
			VK10.vkDestroyFence(dev, fence, null);
		}

		@Override
		public long nanoTime() {
			return System.nanoTime();
		}
	};

	private record PendingFence(VkDevice dev, long fence) {}

	private static volatile Ops ops = NATIVE;
	private static final List<PendingFence> PENDING_FENCES = new ArrayList<>();
	/** Set when any pending fence hit a non-timeout Vulkan error (e.g. device lost) and cannot be safely destroyed. */
	private static volatile boolean unrecoverableFencePending;
	/** Re-entrant cumulative teardown deadline shared across swapchain drain + dual-queue + waitIdle on the owning thread. */
	private static volatile Thread activeTeardownThread;
	private static long activeTeardownDeadlineNs;

	private VulkanQueueWait() {}

	/**
	 * Establishes a cumulative teardown wait budget on the current thread if one is not already
	 * active. Nested calls (e.g. {@code close()} calling {@code destroySwapchain()}) inherit the
	 * outer deadline and return {@code false} so only the outermost frame clears it in {@code finally}.
	 */
	public static boolean beginTeardownBudget(long totalBudgetNs) {
		Thread cur = Thread.currentThread();
		if (activeTeardownThread == cur) {
			return false;
		}
		activeTeardownDeadlineNs = ops.nanoTime() + Math.max(1L, totalBudgetNs);
		activeTeardownThread = cur;
		return true;
	}

	/** Ends a cumulative teardown budget started by {@link #beginTeardownBudget}. */
	public static void endTeardownBudget(boolean ownsBudget) {
		if (ownsBudget && activeTeardownThread == Thread.currentThread()) {
			activeTeardownThread = null;
			activeTeardownDeadlineNs = 0L;
		}
	}

	/** Clamps {@code requestedNs} against any active teardown budget on the current thread (may return {@code <= 0}). */
	public static long remainingTimeoutNs(long requestedNs) {
		long cap = Math.max(0L, requestedNs);
		if (activeTeardownThread != Thread.currentThread()) {
			return cap;
		}
		long rem = activeTeardownDeadlineNs - ops.nanoTime();
		if (rem <= 0L) {
			return 0L;
		}
		return Math.min(cap, rem);
	}

	private static boolean isTransientWaitError(int vkResult) {
		return vkResult == VK10.VK_ERROR_OUT_OF_HOST_MEMORY
			|| vkResult == VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY;
	}

	/**
	 * Submits an optional {@link VkSubmitInfo2} batch (or an empty queue-idle barrier when
	 * {@code submitOrNull == null}) on {@code queue} with a temporary fence and waits up to
	 * {@code timeoutNs} (clamped to any active cumulative teardown budget on this thread). Never
	 * throws on Vulkan error codes; callers inspect the returned {@link Result}.
	 */
	public static Result waitQueueBounded(VkDevice dev, VkQueue queue, VkSubmitInfo2.Buffer submitOrNull,
			long timeoutNs, String label) {
		if (queue == null) {
			return Result.OK;
		}
		VkDevice effectiveDev = dev != null ? dev : queue.getDevice();
		if (effectiveDev == null) {
			EphemeraCommon.LOGGER.warn("Missing VkDevice for {}", label);
			return Result.INVALID_STATE;
		}
		long effectiveTimeoutNs = remainingTimeoutNs(timeoutNs);
		if (effectiveTimeoutNs <= 0L) {
			EphemeraCommon.LOGGER.warn("Teardown wait budget exhausted before submitting {}", label);
			return Result.BUDGET_EXHAUSTED;
		}
		Ops activeOps = ops;
		long fence = activeOps.createFence(effectiveDev);
		if (fence == 0L) {
			EphemeraCommon.LOGGER.warn("Failed to create fence for {}", label);
			return Result.FENCE_CREATE_FAILED;
		}
		int subRes = activeOps.submit(queue, submitOrNull, fence);
		if (subRes != VK10.VK_SUCCESS) {
			VulkanDxgiAsyncPresenter.observeResult(effectiveDev, subRes, label);
			activeOps.destroyFence(effectiveDev, fence);
			EphemeraCommon.LOGGER.warn("Failed to submit {} (VkResult {})", label, subRes);
			return Result.SUBMIT_FAILED;
		}
		long deadlineNs = Math.max(1L, effectiveTimeoutNs);
		long accountedNs = 0L;
		int clockJumps = 0;
		while (true) {
			long remaining = deadlineNs - accountedNs;
			if (remaining <= 0L) {
				trackPendingFence(effectiveDev, fence);
				EphemeraCommon.LOGGER.warn("Timed out after {} ms waiting for {} (retaining in-flight fence safely)",
					deadlineNs / 1_000_000L, label);
				return Result.TIMEOUT;
			}
			long slice = Math.min(remaining, SLICE_NS);
			long t0 = activeOps.nanoTime();
			int waitRes = activeOps.waitFence(effectiveDev, fence, slice);
			if (waitRes == VK10.VK_ERROR_DEVICE_LOST) VulkanDxgiAsyncPresenter.observeResult(effectiveDev, waitRes, label);
			long step = Math.max(0L, activeOps.nanoTime() - t0);
			if (step > SLEEP_JUMP_THRESHOLD_NS && clockJumps < MAX_CLOCK_JUMPS) {
				clockJumps++;
				accountedNs += slice;
			} else {
				accountedNs += waitRes == VK10.VK_TIMEOUT ? Math.max(slice, step) : step;
			}
			if (waitRes == VK10.VK_SUCCESS) {
				activeOps.destroyFence(effectiveDev, fence);
				reapPendingFences();
				return Result.OK;
			}
			if (waitRes != VK10.VK_TIMEOUT) {
				if (isTransientWaitError(waitRes)) {
					trackPendingFence(effectiveDev, fence);
					EphemeraCommon.LOGGER.warn("Transient vkWaitForFences OOM for {} (VkResult {}; retaining fence for deferred reap)", label, waitRes);
				} else {
					unrecoverableFencePending = true;
					EphemeraCommon.LOGGER.warn("vkWaitForFences failed for {} (VkResult {}; retaining fence safely)", label, waitRes);
				}
				return Result.ERROR;
			}
		}
	}

	/**
	 * Waits up to {@code timeoutNs} (clamped to any active cumulative teardown budget) for any
	 * previously timed-out fences to signal and destroys each one upon confirmed
	 * {@code VK_SUCCESS}. Returns {@code true} iff no pending or errored fences remain afterwards.
	 */
	public static boolean awaitPendingFences(long timeoutNs) {
		reapPendingFences();
		if (unrecoverableFencePending) {
			return false;
		}
		List<PendingFence> snapshot;
		synchronized (PENDING_FENCES) {
			if (PENDING_FENCES.isEmpty()) {
				return true;
			}
			snapshot = new ArrayList<>(PENDING_FENCES);
		}
		long effectiveTimeoutNs = remainingTimeoutNs(timeoutNs);
		if (effectiveTimeoutNs <= 0L) {
			return false;
		}
		Ops activeOps = ops;
		long deadlineNs = Math.max(1L, effectiveTimeoutNs);
		long accountedNs = 0L;
		int clockJumps = 0;
		for (PendingFence pf : snapshot) {
			while (true) {
				long remaining = deadlineNs - accountedNs;
				if (remaining <= 0L) {
					return false;
				}
				long slice = Math.min(remaining, SLICE_NS);
				long t0 = activeOps.nanoTime();
				int waitRes = activeOps.waitFence(pf.dev(), pf.fence(), slice);
				if (waitRes == VK10.VK_ERROR_DEVICE_LOST) VulkanDxgiAsyncPresenter.observeResult(pf.dev(), waitRes, "pending fence wait");
				long step = Math.max(0L, activeOps.nanoTime() - t0);
				if (step > SLEEP_JUMP_THRESHOLD_NS && clockJumps < MAX_CLOCK_JUMPS) {
					clockJumps++;
					accountedNs += slice;
				} else {
					accountedNs += waitRes == VK10.VK_TIMEOUT ? Math.max(slice, step) : step;
				}
				if (waitRes == VK10.VK_SUCCESS) {
					boolean removed;
					synchronized (PENDING_FENCES) {
						removed = PENDING_FENCES.remove(pf);
					}
					if (removed) {
						activeOps.destroyFence(pf.dev(), pf.fence());
					}
					break;
				}
				if (waitRes != VK10.VK_TIMEOUT) {
					if (!isTransientWaitError(waitRes)) {
						synchronized (PENDING_FENCES) {
							PENDING_FENCES.remove(pf);
						}
						unrecoverableFencePending = true;
					}
					return false;
				}
			}
		}
		return !hasPendingFences();
	}

	/** Non-blocking poll that destroys any previously timed-out fence whose status is now {@code VK_SUCCESS}. */
	public static void reapPendingFences() {
		Ops activeOps = ops;
		synchronized (PENDING_FENCES) {
			for (int i = PENDING_FENCES.size() - 1; i >= 0; i--) {
				PendingFence pf = PENDING_FENCES.get(i);
				int status = activeOps.getFenceStatus(pf.dev(), pf.fence());
				if (status == VK10.VK_ERROR_DEVICE_LOST) VulkanDxgiAsyncPresenter.observeResult(pf.dev(), status, "pending fence poll");
				if (status == VK10.VK_SUCCESS) {
					PENDING_FENCES.remove(i);
					activeOps.destroyFence(pf.dev(), pf.fence());
				} else if (status != VK10.VK_NOT_READY && !isTransientWaitError(status)) {
					// Device lost or invalid state: stop polling and retain handle safely until process exit.
					PENDING_FENCES.remove(i);
					unrecoverableFencePending = true;
				}
			}
		}
	}

	/** True when at least one timed-out or errored queue-wait fence has not yet completed cleanly. */
	public static boolean hasPendingFences() {
		if (unrecoverableFencePending) {
			return true;
		}
		synchronized (PENDING_FENCES) {
			return !PENDING_FENCES.isEmpty();
		}
	}

	private static void trackPendingFence(VkDevice dev, long fence) {
		synchronized (PENDING_FENCES) {
			if (PENDING_FENCES.size() < MAX_PENDING_FENCES) {
				PENDING_FENCES.add(new PendingFence(dev, fence));
			} else {
				unrecoverableFencePending = true;
			}
		}
	}

	/** Tests only: installs deterministic fence ops and clears pending fence state. */
	static void useTestOps(Ops testOps) {
		ops = testOps != null ? testOps : NATIVE;
		resetForTest();
	}

	static void resetForTest() {
		synchronized (PENDING_FENCES) {
			PENDING_FENCES.clear();
		}
		unrecoverableFencePending = false;
		activeTeardownThread = null;
		activeTeardownDeadlineNs = 0L;
	}

	static int pendingFenceCountForTest() {
		synchronized (PENDING_FENCES) {
			return PENDING_FENCES.size();
		}
	}
}
