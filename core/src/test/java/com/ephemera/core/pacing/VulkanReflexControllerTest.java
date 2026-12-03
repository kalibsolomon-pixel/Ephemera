package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VulkanReflexControllerTest {
	@Test
	void convergesToEmptyGpuQueueOnGpuBoundWorkload() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long cpuNs = 450_000L;
		long gpuNs = 560_000L; // GPU slower than CPU by 110 us
		long nowNs = 1_000_000_000L;
		long gpuFreeAtNs = nowNs;

		int emptyQueueFrames = 0;
		for (int frame = 0; frame < 40; frame++) {
			boolean prevDoneAtHead = nowNs >= gpuFreeAtNs;
			long waitNs = ctrl.computePreInputWaitNs(nowNs, prevDoneAtHead);
			nowNs += waitNs;
			nowNs += cpuNs; // CPU extract + render

			boolean prevDoneAtSubmit = nowNs >= gpuFreeAtNs;
			if (frame >= 10 && prevDoneAtSubmit) {
				emptyQueueFrames++;
			}
			ctrl.observeAtSubmit(nowNs, prevDoneAtSubmit, 0L);
			gpuFreeAtNs = Math.max(gpuFreeAtNs, nowNs) + gpuNs;
		}
		// Controller should converge quickly so steady-state submits land on an empty GPU queue
		// with delay hugging ~110 us (gpuNs - cpuNs).
		assertTrue(emptyQueueFrames >= 20, "Expected mostly empty-queue submits, got " + emptyQueueFrames);
		assertTrue(ctrl.preInputDelayNs() >= 80_000L && ctrl.preInputDelayNs() <= 200_000L,
			"Expected converged delay near 110 us, got " + ctrl.preInputDelayNs());
	}

	@Test
	void decaysToZeroWhenCpuBoundOrCapped() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long nowNs = 1_000_000_000L;
		// Prime with queue pressure
		for (int i = 0; i < 6; i++) {
			nowNs += 500_000L;
			ctrl.observeAtSubmit(nowNs, false, 0L);
		}
		assertTrue(ctrl.preInputDelayNs() > 100_000L);

		// Now switch to CPU-bound / capped (previous frame always done)
		for (int i = 0; i < 40; i++) {
			nowNs += 2_000_000L;
			assertEquals(0L, ctrl.computePreInputWaitNs(nowNs, true));
			ctrl.observeAtSubmit(nowNs, true, 0L);
		}
		assertEquals(0L, ctrl.preInputDelayNs());
	}

	@Test
	void respondsToPostInputHarvestStalls() {
		VulkanReflexController ctrl = new VulkanReflexController();
		long nowNs = 1_000_000_000L;
		ctrl.observeAtSubmit(nowNs, true, 0L);
		nowNs += 600_000L;
		// Even if previous GPU submit finished, a 160 us post-input harvest stall increases pre-input delay
		ctrl.observeAtSubmit(nowNs, true, 160_000L);
		assertTrue(ctrl.preInputDelayNs() >= 80_000L);
	}
}
