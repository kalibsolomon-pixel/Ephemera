package com.ephemera.render.backend;

import com.mojang.blaze3d.GpuDeviceLossException;
import com.mojang.blaze3d.vulkan.VulkanUtils;
import java.util.function.IntSupplier;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import org.lwjgl.vulkan.VK10;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Recovery and diagnostics for Vulkan queue submissions and frame-retirement waits.
 *
 * <p>Minecraft discards the native {@code VkResult} from {@code vkQueueSubmit2KHR}. A transient
 * out-of-memory refusal leaves all semaphores and resources untouched per the Vulkan specification,
 * so retrying with bounded backoff lets in-flight frames retire and release memory instead of
 * crashing or stalling the queue. Permanent failures (such as {@code VK_ERROR_DEVICE_LOST}) fail
 * immediately with the real Vulkan result.
 *
 * <p>For frame retirement waits, unifies a 15-second monotonic wall-clock budget across all Vulkan
 * Minecraft versions, checking in 16 ms slices with timeline counter rechecks and rich worker
 * diagnostics at 5 s and on timeout.
 */
public final class VulkanSubmitGuard {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/VulkanSubmit");
	/** Shorter than the 5 s submit wait, so a refused submit reports itself rather than timing out. */
	static final long OOM_RETRY_BUDGET_NS = 3_000_000_000L;
	static final long OOM_MAX_PAUSE_MS = 50L;
	/** Vanilla's fatal frame-retirement timeout threshold. */
	public static final long VANILLA_STALL_TIMEOUT_NS = 5_000_000_000L;
	/** Vanilla 26.4+'s immediate follow-up retry timeout. */
	public static final long VANILLA_FOLLOWUP_TIMEOUT_NS = 1_000_000_000L;
	/** Real PvP server-transfer stalls can last 5-6+ s before recovering; allow 15 s total. */
	static final long TOTAL_RETIREMENT_BUDGET_NS = 15_000_000_000L;
	static final long SLICE_NS = 16_000_000L;
	/** Any single 16 ms slice jumping more than 1 s is treated as OS sleep/resume, not a GPU stall. */
	static final long CLOCK_JUMP_THRESHOLD_NS = 1_000_000_000L;
	/** Forgive at most 2 OS sleep jumps per wait so repeated >1 s driver stalls cannot stretch 15 s forever. */
	static final int MAX_CLOCK_JUMP_FORGIVENESS = 2;

	private VulkanSubmitGuard() {}

	/**
	 * Executes {@code submitCall} (typically {@code vkQueueSubmit2KHR}), retrying transient Vulkan
	 * out-of-memory refusals with bounded backoff and throwing immediately on fatal errors.
	 */
	public static int submit(IntSupplier submitCall) {
		int result = submitCall.getAsInt();
		if (result != VK10.VK_SUCCESS) {
			return recoverSubmit(result, submitCall, OOM_RETRY_BUDGET_NS, OOM_MAX_PAUSE_MS);
		}
		return result;
	}

	static int recoverSubmit(int result, IntSupplier resubmit, long budgetNs, long maxPauseMs) {
		int first = result;
		int attempts = 0;
		long start = System.nanoTime();
		long pauseMs = 1L;
		boolean interrupted = false;
		try {
			while (isTransientOutOfMemory(result)) {
				long elapsed = System.nanoTime() - start;
				if (elapsed >= budgetNs) {
					break;
				}
				if (attempts++ == 0) {
					LOGGER.warn("Vulkan driver refused frame submission ({}), retrying for up to {} ms",
						resultName(result), budgetNs / 1_000_000L);
				}
				long remainingMs = Math.max(1L, (budgetNs - elapsed) / 1_000_000L);
				long sleepMs = Math.min(pauseMs, remainingMs);
				try {
					Thread.sleep(sleepMs);
				} catch (InterruptedException e) {
					interrupted = true;
				}
				pauseMs = Math.min(maxPauseMs, pauseMs * 2L);
				result = resubmit.getAsInt();
			}
		} finally {
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}
		if (result == VK10.VK_SUCCESS) {
			LOGGER.warn("Vulkan driver accepted frame submission after {} retries ({} ms, initial {})",
				attempts, (System.nanoTime() - start) / 1_000_000L, resultName(first));
			return result;
		}
		String message = "vkQueueSubmit2KHR failed with " + resultName(result)
			+ (attempts > 0 ? " after " + attempts + " retries (" + ((System.nanoTime() - start) / 1_000_000L) + " ms)" : "");
		if (result == VK10.VK_ERROR_DEVICE_LOST) {
			throw new GpuDeviceLossException(message);
		}
		throw new IllegalStateException(message);
	}

	static boolean isTransientOutOfMemory(int result) {
		return result == VK10.VK_ERROR_OUT_OF_HOST_MEMORY || result == VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY;
	}

	private static String resultName(int result) {
		try {
			return VulkanUtils.resultToString(result) + " (" + result + ")";
		} catch (Throwable ignored) {
			return "VkResult " + result;
		}
	}

	/**
	 * Waits for {@code submitIndex} to retire on the GPU timeline using a 15-second monotonic
	 * wall-clock budget, checking in 16 ms slices with timeline counter rechecks and worker-state
	 * diagnostics at 5 s and on timeout.
	 */
	public static boolean awaitFrameRetirement(long submitIndex, LongPredicate waitSlice, LongSupplier completedCounter) {
		return awaitFrameRetirement(
			submitIndex,
			waitSlice,
			completedCounter,
			() -> VulkanAsyncPresenter.awaitSubmitted(submitIndex),
			VulkanAsyncPresenter::describeState,
			VANILLA_STALL_TIMEOUT_NS,
			TOTAL_RETIREMENT_BUDGET_NS,
			SLICE_NS
		);
	}

	static boolean awaitFrameRetirement(
		long submitIndex,
		LongPredicate waitSlice,
		LongSupplier completedCounter,
		Runnable ensureSubmitted,
		java.util.function.Supplier<String> stateSupplier,
		long warnNs,
		long totalBudgetNs,
		long sliceNs
	) {
		return awaitFrameRetirement(
			submitIndex, waitSlice, completedCounter, ensureSubmitted, stateSupplier,
			System::nanoTime, warnNs, totalBudgetNs, sliceNs, CLOCK_JUMP_THRESHOLD_NS
		);
	}

	static boolean awaitFrameRetirement(
		long submitIndex,
		LongPredicate waitSlice,
		LongSupplier completedCounter,
		Runnable ensureSubmitted,
		java.util.function.Supplier<String> stateSupplier,
		LongSupplier clock,
		long warnNs,
		long totalBudgetNs,
		long sliceNs,
		long clockJumpThresholdNs
	) {
		// Track max(requestedSlice, non-jump wall elapsed) so real oversleeps never stretch past
		// the 15 s budget, spurious zero-time VK_TIMEOUT returns never spin, and PC sleep/resume
		// jumps forgive at most MAX_CLOCK_JUMP_FORGIVENESS times without concealing real stalls.
		long accountedNs = 0L;
		int jumpsForgiven = 0;
		boolean warned = false;
		while (accountedNs < totalBudgetNs) {
			long phaseLimit = warned ? totalBudgetNs : Math.min(warnNs, totalBudgetNs);
			long remainingNs = phaseLimit - accountedNs;
			if (remainingNs <= 0L) {
				if (!warned) {
					warned = true;
					// If lane 0 failed or stalled issuing the submit, report that root cause directly.
					ensureSubmitted.run();
					long completed = completedCounter.getAsLong();
					if (completed >= submitIndex) {
						LOGGER.warn("Vulkan frame submit {} completed on counter recheck after {} ms (counter {})",
							submitIndex, accountedNs / 1_000_000L, completed);
						return true;
					}
					LOGGER.warn("Vulkan frame submit {} has not finished after {} ms (GPU reached {}, {}); continuing wait up to {} ms",
						submitIndex, accountedNs / 1_000_000L,
						completed, stateSupplier.get(), totalBudgetNs / 1_000_000L);
				}
				continue;
			}
			long slice = Math.min(remainingNs, sliceNs);
			long beforeNs = clock.getAsLong();
			if (waitSlice.test(slice)) {
				if (warned) {
					long afterNs = clock.getAsLong();
					long wallNs = Math.max(0L, afterNs - beforeNs);
					boolean isJump = isClockJump(wallNs, slice, clockJumpThresholdNs) && jumpsForgiven < MAX_CLOCK_JUMP_FORGIVENESS;
					long step = isJump ? slice : Math.max(slice, wallNs);
					LOGGER.warn("Vulkan frame submit {} recovered after {} ms (counter {})",
						submitIndex, (accountedNs + step) / 1_000_000L, completedCounter.getAsLong());
				}
				return true;
			}
			long afterNs = clock.getAsLong();
			long sliceWallNs = Math.max(0L, afterNs - beforeNs);
			if (isClockJump(sliceWallNs, slice, clockJumpThresholdNs) && jumpsForgiven < MAX_CLOCK_JUMP_FORGIVENESS) {
				jumpsForgiven++;
				accountedNs += slice;
			} else {
				accountedNs += Math.max(slice, sliceWallNs);
			}
		}
		// Final real timeline counter recheck before declaring timeout.
		ensureSubmitted.run();
		long completed = completedCounter.getAsLong();
		if (completed >= submitIndex) {
			LOGGER.warn("Vulkan frame submit {} completed on final counter recheck after {} ms (counter {})",
				submitIndex, accountedNs / 1_000_000L, completed);
			return true;
		}
		LOGGER.error("Vulkan frame submit {} still incomplete after {} ms (GPU reached {}, {})",
			submitIndex, accountedNs / 1_000_000L, completed, stateSupplier.get());
		return false;
	}

	private static boolean isClockJump(long wallNs, long sliceNs, long jumpThresholdNs) {
		return jumpThresholdNs > 0L && wallNs > Math.max(jumpThresholdNs, sliceNs * 4L);
	}
}
