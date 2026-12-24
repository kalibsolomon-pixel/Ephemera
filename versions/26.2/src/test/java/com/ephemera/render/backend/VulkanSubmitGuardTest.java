package com.ephemera.render.backend;

import com.mojang.blaze3d.GpuDeviceLossException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VulkanSubmitGuardTest {
	@Test
	void submitReturnsImmediatelyOnSuccess() {
		AtomicInteger calls = new AtomicInteger();
		int res = VulkanSubmitGuard.submit(() -> {
			calls.incrementAndGet();
			return VK10.VK_SUCCESS;
		});
		assertEquals(VK10.VK_SUCCESS, res);
		assertEquals(1, calls.get());
	}

	@Test
	void submitRetriesTransientOutOfMemoryUntilSuccess() {
		int[] results = {
			VK10.VK_ERROR_OUT_OF_HOST_MEMORY,
			VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY,
			VK10.VK_SUCCESS
		};
		AtomicInteger idx = new AtomicInteger();
		int res = VulkanSubmitGuard.recoverSubmit(
			results[0],
			() -> results[idx.incrementAndGet()],
			TimeUnit.SECONDS.toNanos(1),
			5L
		);
		assertEquals(VK10.VK_SUCCESS, res);
		assertEquals(2, idx.get());
	}

	@Test
	void submitThrowsAfterOutOfMemoryBudgetExhausted() {
		AtomicInteger attempts = new AtomicInteger();
		IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
			VulkanSubmitGuard.recoverSubmit(
				VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY,
				() -> {
					attempts.incrementAndGet();
					return VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY;
				},
				TimeUnit.MILLISECONDS.toNanos(40),
				5L
			)
		);
		assertTrue(attempts.get() >= 2, "expected multiple retry attempts, got " + attempts.get());
		assertTrue(ex.getMessage().contains("retries"), ex.getMessage());
	}

	@Test
	void submitThrowsDeviceLossImmediatelyWithoutRetry() {
		AtomicInteger retries = new AtomicInteger();
		assertThrows(GpuDeviceLossException.class, () ->
			VulkanSubmitGuard.recoverSubmit(
				VK10.VK_ERROR_DEVICE_LOST,
				() -> {
					retries.incrementAndGet();
					return VK10.VK_SUCCESS;
				},
				TimeUnit.SECONDS.toNanos(1),
				5L
			)
		);
		assertEquals(0, retries.get(), "VK_ERROR_DEVICE_LOST must never retry");
	}

	@Test
	void sleepClockJumpDoesNotExhaustRetirementBudget() {
		long[] fakeClock = {1_000_000_000L};
		AtomicInteger slices = new AtomicInteger();
		boolean done = VulkanSubmitGuard.awaitFrameRetirement(
			101L,
			sliceNs -> {
				int n = slices.incrementAndGet();
				if (n == 2) {
					// Simulate 20-second PC sleep/resume during slice 2.
					fakeClock[0] += TimeUnit.SECONDS.toNanos(20);
					return false;
				}
				fakeClock[0] += sliceNs;
				return n == 5;
			},
			() -> 100L,
			() -> {},
			() -> "sleep-test",
			() -> fakeClock[0],
			TimeUnit.SECONDS.toNanos(5),
			TimeUnit.SECONDS.toNanos(15),
			TimeUnit.MILLISECONDS.toNanos(16),
			VulkanSubmitGuard.CLOCK_JUMP_THRESHOLD_NS
		);
		assertTrue(done, "PC sleep jump must charge only one slice and let retirement succeed");
		assertEquals(5, slices.get());
	}

	@Test
	void repeatedClockJumpsExceedingLimitStillTimeOut() {
		long[] fakeClock = {1_000_000_000L};
		AtomicInteger slices = new AtomicInteger();
		boolean done = VulkanSubmitGuard.awaitFrameRetirement(
			102L,
			sliceNs -> {
				slices.incrementAndGet();
				// Every slice stalls 6 seconds (simulating genuine repeated driver/VM stalls, not one sleep).
				fakeClock[0] += TimeUnit.SECONDS.toNanos(6);
				return false;
			},
			() -> 100L,
			() -> {},
			() -> "repeated-stall-test",
			() -> fakeClock[0],
			TimeUnit.SECONDS.toNanos(5),
			TimeUnit.SECONDS.toNanos(15),
			TimeUnit.MILLISECONDS.toNanos(16),
			VulkanSubmitGuard.CLOCK_JUMP_THRESHOLD_NS
		);
		assertFalse(done, "repeated >1s stalls past the jump-forgiveness cap must still hit the 15s budget");
		// 2 forgiven jumps (32 ms) + 3 counted 6 s stalls (18 s >= 15 s) = 5 slices total.
		assertEquals(5, slices.get());
	}

	@Test
	void submitPreservesInterruptStatusDuringRetry() {
		AtomicInteger calls = new AtomicInteger();
		Thread.currentThread().interrupt();
		try {
			int res = VulkanSubmitGuard.recoverSubmit(
				VK10.VK_ERROR_OUT_OF_HOST_MEMORY,
				() -> calls.incrementAndGet() >= 2 ? VK10.VK_SUCCESS : VK10.VK_ERROR_OUT_OF_HOST_MEMORY,
				TimeUnit.SECONDS.toNanos(1),
				5L
			);
			assertEquals(VK10.VK_SUCCESS, res);
			assertTrue(Thread.currentThread().isInterrupted(), "interrupt flag must be restored");
		} finally {
			Thread.interrupted();
		}
	}

	@Test
	void awaitFrameRetirementRecoversAfterWarnThreshold() {
		long startNs = System.nanoTime();
		AtomicInteger submitChecks = new AtomicInteger();
		AtomicInteger slices = new AtomicInteger();
		boolean done = VulkanSubmitGuard.awaitFrameRetirement(
			42L,
			sliceNs -> {
				slices.incrementAndGet();
				try {
					Thread.sleep(5L);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				return System.nanoTime() - startNs >= TimeUnit.MILLISECONDS.toNanos(35);
			},
			() -> 41L,
			submitChecks::incrementAndGet,
			() -> "test-state",
			TimeUnit.MILLISECONDS.toNanos(15),
			TimeUnit.MILLISECONDS.toNanos(200),
			TimeUnit.MILLISECONDS.toNanos(5)
		);
		assertTrue(done);
		assertEquals(1, submitChecks.get(), "warn threshold should check async submit once");
		assertTrue(slices.get() >= 3);
	}

	@Test
	void awaitFrameRetirementSucceedsWhenCounterRecheckReachesTarget() {
		AtomicInteger slices = new AtomicInteger();
		boolean done = VulkanSubmitGuard.awaitFrameRetirement(
			50L,
			sliceNs -> {
				slices.incrementAndGet();
				try {
					Thread.sleep(6L);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				return false;
			},
			() -> 50L,
			() -> {},
			() -> "test-state",
			TimeUnit.MILLISECONDS.toNanos(10),
			TimeUnit.MILLISECONDS.toNanos(200),
			TimeUnit.MILLISECONDS.toNanos(5)
		);
		assertTrue(done, "timeline counter >= target must complete immediately on recheck");
	}

	@Test
	void awaitFrameRetirementReturnsFalseAfterBudgetExhausted() {
		AtomicInteger submitChecks = new AtomicInteger();
		boolean done = VulkanSubmitGuard.awaitFrameRetirement(
			99L,
			sliceNs -> {
				try {
					Thread.sleep(5L);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				return false;
			},
			() -> 97L,
			submitChecks::incrementAndGet,
			() -> "test-state",
			TimeUnit.MILLISECONDS.toNanos(15),
			TimeUnit.MILLISECONDS.toNanos(45),
			TimeUnit.MILLISECONDS.toNanos(5)
		);
		assertFalse(done);
		assertEquals(2, submitChecks.get(), "should check submit at warn threshold and final timeout");
	}

	@Test
	void awaitFrameRetirementPropagatesAsyncSubmitFailure() {
		assertThrows(IllegalStateException.class, () ->
			VulkanSubmitGuard.awaitFrameRetirement(
				77L,
				sliceNs -> {
					try {
						Thread.sleep(5L);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
					return false;
				},
				() -> 75L,
				() -> { throw new IllegalStateException("worker submit failed"); },
				() -> "test-state",
				TimeUnit.MILLISECONDS.toNanos(10),
				TimeUnit.MILLISECONDS.toNanos(100),
				TimeUnit.MILLISECONDS.toNanos(5)
			)
		);
	}
}
