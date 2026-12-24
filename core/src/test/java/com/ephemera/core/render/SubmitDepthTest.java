package com.ephemera.core.render;

import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SubmitDepthTest {
	@Test
	void asyncPresentationAloneCannotEnableDepthThree() {
		assertFalse(SubmitDepth.supportsDeepAcquire(false, 0, 4));
		assertFalse(SubmitDepth.supportsDeepAcquire(false, 2, 3));
		assertFalse(SubmitDepth.supportsDeepAcquire(true, 2, 5));
		assertTrue(SubmitDepth.supportsDeepAcquire(false, 2, 4));
	}

	@Test
	void onlyUncappedThroughputFramesQueueDeeper() {
		assertEquals(SubmitDepth.DEEP, SubmitDepth.select(true, true, false));
		assertEquals(SubmitDepth.MAX, SubmitDepth.select(true, true, false, true));
		assertEquals(SubmitDepth.DEEP, SubmitDepth.select(true, true, false, false));
		assertEquals(SubmitDepth.VANILLA, SubmitDepth.select(false, true, false));
		assertEquals(SubmitDepth.VANILLA, SubmitDepth.select(true, false, false));
		assertEquals(SubmitDepth.VANILLA, SubmitDepth.select(true, true, true), "Reflex is draining the queue");
		assertEquals(SubmitDepth.VANILLA, SubmitDepth.select(true, false, false, true));
	}

	@Test
	void neverWaitsOnTheCurrentSubmitOrPastTheRing() {
		for (int depth = -5; depth <= 10; depth++) {
			long wait = SubmitDepth.retireIndex(100L, depth);
			assertTrue(wait < 100L, "depth " + depth);
			assertTrue(wait >= 100L - SubmitDepth.MAX, "depth " + depth);
		}
	}

	/**
	 * Simulates submits with the depth changing at random, including 3 -> 2 -> 3 transitions.
	 * Every ring slot (pools, destruction queue, fences) must have been retired before reuse,
	 * and the waited index must never move backwards.
	 */
	@Test
	void depthChangesKeepEveryRingSlotRetiredBeforeReuse() {
		Random random = new Random(42);
		long completed = 0L;
		long lastWait = Long.MIN_VALUE;
		long[] slotUser = new long[SubmitDepth.MAX];
		Arrays.fill(slotUser, Long.MIN_VALUE);
		int prevDepth = SubmitDepth.VANILLA;
		for (long next = SubmitDepth.MAX; next < 10_000L; next++) {
			// Record into the slot of submit "next - 1", then submit it and advance to "next".
			long submitted = next - 1L;
			int slot = (int) (submitted % SubmitDepth.MAX);
			assertTrue(slotUser[slot] <= completed, "slot reused while submit " + slotUser[slot] + " runs");
			slotUser[slot] = submitted;
			int desired = SubmitDepth.select(true, random.nextInt(3) != 0, random.nextInt(5) == 0, random.nextBoolean());
			int depth = SubmitDepth.ramp(prevDepth, desired);
			prevDepth = depth;
			long wait = SubmitDepth.retireIndex(next, depth);
			assertTrue(wait >= lastWait, "wait moved back from " + lastWait + " to " + wait);
			lastWait = wait;
			completed = Math.max(completed, wait);
			// The GPU sometimes runs ahead of the minimum, never behind it.
			if (random.nextBoolean()) {
				completed = Math.max(completed, submitted - random.nextInt(2));
			}
		}
	}

	@Test
	void retiresBySubmitIndexWithoutAskingTheGpu() {
		assertFalse(SubmitDepth.retired(-1L, 100L, 99L), "never stamped");
		assertFalse(SubmitDepth.retired(100L, 100L, Long.MIN_VALUE), "still recording");
		assertFalse(SubmitDepth.retired(100L - SubmitDepth.MAX, 100L, Long.MIN_VALUE), "within the deepest queue");
		assertTrue(SubmitDepth.retired(100L - SubmitDepth.MAX - 1L, 100L, Long.MIN_VALUE), "past every depth's wait");
		assertTrue(SubmitDepth.retired(99L, 100L, 99L), "backend saw it complete");
		assertFalse(SubmitDepth.retired(99L, 100L, 98L));
	}

	/**
	 * Per-frame instancing ring: every frame stamps a few slots with the submit it records into
	 * and retires them. Pooled through {@link RetiringPool} with {@link SubmitDepth#retired}, a
	 * slot is never handed out while the GPU may read it, and the steady state needs a bounded
	 * number of slots (no per-frame fence, no growth).
	 */
	@Test
	void instancedRingNeverReusesASlotTheGpuMayRead() {
		final class Slot {
			long submit = -1L;
		}
		Random random = new Random(7);
		long[] clock = {0L, Long.MIN_VALUE}; // current submit, backend-known completed
		long[] gpuCompleted = {Long.MIN_VALUE};
		RetiringPool<Slot> pool = new RetiringPool<>(new RetiringPool.Retirement<>() {
			@Override
			public boolean done(Slot slot) {
				return SubmitDepth.retired(slot.submit, clock[0], clock[1]);
			}

			@Override
			public void destroy(Slot slot) {
			}
		}, 32);
		int maxLive = 0;
		for (long frame = 0L; frame < 20_000L; frame++) {
			clock[0] = frame;
			int uses = 2 + random.nextInt(3);
			for (int i = 0; i < uses; i++) {
				Slot slot = pool.acquire(s -> true);
				if (slot == null) {
					assertTrue(pool.canCreate(), "ring exhausted at frame " + frame);
					slot = new Slot();
					pool.created();
				} else {
					assertTrue(slot.submit <= gpuCompleted[0] || frame - slot.submit > SubmitDepth.MAX,
						"slot from submit " + slot.submit + " reused at " + frame);
				}
				slot.submit = frame;
				pool.retire(slot);
			}
			maxLive = Math.max(maxLive, pool.live());
			// Submit: the GPU finishes at least next - MAX, sometimes more; Vulkan reports it.
			long floor = frame + 1L - SubmitDepth.MAX;
			gpuCompleted[0] = Math.max(gpuCompleted[0], random.nextBoolean() ? frame : floor);
			clock[1] = random.nextInt(4) == 0 ? Long.MIN_VALUE : gpuCompleted[0];
		}
		assertTrue(maxLive <= 4 * (SubmitDepth.MAX + 2), "live slots " + maxLive);
	}
}
